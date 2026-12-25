#!/usr/bin/env bash
set -Eeuo pipefail
cd "$(dirname "$0")/.."

# Wave 7C（ADR-0388）：真实 kind 集群 + 真实 RustFS S3 跨 Region 分布式 PITR 灾难恢复 E2E
# 验收闭环：
#   1. 部署真实 rustfs/rustfs:latest S3 服务并等待 /health/ready 就绪；
#   2. 生成临时 RFC 5280 CA + PKCS#8 Gateway TLS Secret 与外部 S3 凭据 Secret；
#   3. 执行真实 helm install（tieringKv.mode=cluster, meta=1, storage=2, gateway=1,
#      persistence.enabled=true 真实 PVC, Gateway TLS+AUTH, tieringKv.cluster.pitr.enabled=true -> RustFS）；
#   4. Batch 1 跨 Region 写入 + BGSAVE → 直接以 AWS SigV4 查询真实 RustFS 验证 cluster-manifest.json 与双 Region checkpoint.snap 落桶；
#   5. Batch 2 增量写入与覆写 → CLUSTER.PITR.FLUSH → CLUSTER.TSO 锁定精确 T_good → 核验 .clog/.mlog 落桶；
#   6. 注入灾难（批量 DEL + 脏覆写 "CORRUPTED" + 灾后毒键 "disaster:*" + FLUSH）并确认活集群已污染；
#   7. 缩容 gateway=0 / storage=0，运行非 root K8s Restore Job 执行 ClusterPitrRestoreCli 仅从 RustFS S3 恢复至 T_good；
#   8. 扩容恢复 storage=2 / gateway=1，TLS+AUTH 逐键核验 100% 灾前精确状态与灾后新写可用；
#   9. 干净 helm uninstall 并核验零残留 Pod。

CLUSTER="${TIERINGKV_HELM_CLUSTER_PITR_KIND:-tiering-kv-cluster-pitr}"
NS="tiering-kv-cluster-pitr"
RELEASE="tkp"
TAG="${TIERINGKV_HELM_CLUSTER_PITR_TAG:-helm-cluster-pitr-e2e}"
CLUSTER_PWD="HelmPitrE2e!2026"
CLUSTER_ID="kind-pitr-e2e"
S3_ACCESS_KEY="pitradmin"
S3_SECRET_KEY="PitrSecret!2026"
S3_BUCKET="tiering-cluster-pitr"
S3_PREFIX="pitr/"
TLS_SECRET="tkp-tls-secret"
S3_SECRET="tkp-s3-creds"
WORK_DIR=""

PF_PIDS=()
cleanup_pf() {
  for pid in "${PF_PIDS[@]:-}"; do
    if [[ -n "${pid}" ]]; then
      kill "${pid}" 2>/dev/null || true
      wait "${pid}" 2>/dev/null || true
    fi
  done
  PF_PIDS=()
}

cleanup_all() {
  cleanup_pf
  if [[ -n "${WORK_DIR}" && -d "${WORK_DIR}" ]]; then
    rm -rf "${WORK_DIR}"
  fi
}

dump_diagnostics() {
  echo "=== Helm Cluster PITR kind E2E Diagnostics ===" >&2
  helm -n "${NS}" list >&2 || true
  kubectl -n "${NS}" get all,pvc,pdb,cm,secret,job >&2 || true
  kubectl -n "${NS}" get events --sort-by=.metadata.creationTimestamp >&2 || true
  for comp in metadata storage gateway; do
    echo "--- logs ${comp} ---" >&2
    kubectl -n "${NS}" logs -l "app.kubernetes.io/component=${comp}" --tail=80 >&2 || true
  done
  echo "--- logs rustfs ---" >&2
  kubectl -n "${NS}" logs deploy/rustfs --tail=60 >&2 || true
  echo "--- logs restore job ---" >&2
  kubectl -n "${NS}" logs job/tkp-pitr-restore --tail=120 >&2 || true
}

trap dump_diagnostics ERR
trap cleanup_all EXIT INT TERM

deploy_rustfs() {
  kubectl -n "${NS}" apply -f - <<EOF
apiVersion: apps/v1
kind: Deployment
metadata:
  name: rustfs
  labels:
    app: rustfs
spec:
  replicas: 1
  selector:
    matchLabels:
      app: rustfs
  template:
    metadata:
      labels:
        app: rustfs
    spec:
      containers:
        - name: rustfs
          image: rustfs/rustfs:latest
          imagePullPolicy: IfNotPresent
          env:
            - name: RUSTFS_ACCESS_KEY
              value: "${S3_ACCESS_KEY}"
            - name: RUSTFS_SECRET_KEY
              value: "${S3_SECRET_KEY}"
          ports:
            - name: s3
              containerPort: 9000
          volumeMounts:
            - name: data
              mountPath: /data
          readinessProbe:
            httpGet:
              path: /health/ready
              port: 9000
            initialDelaySeconds: 3
            periodSeconds: 3
          resources:
            requests:
              cpu: 50m
              memory: 128Mi
            limits:
              cpu: 500m
              memory: 384Mi
      volumes:
        - name: data
          emptyDir: {}
---
apiVersion: v1
kind: Service
metadata:
  name: rustfs
spec:
  selector:
    app: rustfs
  ports:
    - name: s3
      port: 9000
      targetPort: 9000
EOF
  kubectl -n "${NS}" rollout status deploy/rustfs --timeout=120s
  echo "[helm-cluster-pitr-e2e] OK: Real RustFS S3 service ready in namespace ${NS}"
}

generate_secrets() {
  WORK_DIR="$(mktemp -d)"
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "${WORK_DIR}/ca.key" 2>/dev/null
  openssl req -x509 -new -nodes -key "${WORK_DIR}/ca.key" -sha256 -days 2 \
    -subj "/CN=Tiering-KV-Cluster-PITR-E2E-CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -addext "subjectKeyIdentifier=hash" \
    -out "${WORK_DIR}/ca.crt"

  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "${WORK_DIR}/tls.key" 2>/dev/null
  openssl req -new -key "${WORK_DIR}/tls.key" \
    -subj "/CN=${RELEASE}-tiering-kv-gateway" -out "${WORK_DIR}/server.csr"
  cat > "${WORK_DIR}/server.ext" <<EOF
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:${RELEASE}-tiering-kv-gateway,DNS:${RELEASE}-tiering-kv-gateway.${NS}.svc,DNS:${RELEASE}-tiering-kv-gateway.${NS}.svc.cluster.local,DNS:localhost,IP:127.0.0.1
EOF
  openssl x509 -req -in "${WORK_DIR}/server.csr" -CA "${WORK_DIR}/ca.crt" -CAkey "${WORK_DIR}/ca.key" \
    -CAcreateserial -out "${WORK_DIR}/tls.crt" -days 2 -sha256 -extfile "${WORK_DIR}/server.ext" 2>/dev/null

  kubectl -n "${NS}" create secret generic "${TLS_SECRET}" \
    --from-file=tls.crt="${WORK_DIR}/tls.crt" \
    --from-file=tls.key="${WORK_DIR}/tls.key" \
    --from-file=ca.crt="${WORK_DIR}/ca.crt" \
    --dry-run=client -o yaml | kubectl apply -f -

  kubectl -n "${NS}" create secret generic "${S3_SECRET}" \
    --from-literal=access-key="${S3_ACCESS_KEY}" \
    --from-literal=secret-key="${S3_SECRET_KEY}" \
    --dry-run=client -o yaml | kubectl apply -f -
  echo "[helm-cluster-pitr-e2e] OK: Generated ephemeral TLS Secret (${TLS_SECRET}) & S3 Secret (${S3_SECRET})"
}

start_port_forwards() {
  cleanup_pf
  kubectl -n "${NS}" port-forward "svc/${RELEASE}-tiering-kv-gateway" 16390:6379 >"${WORK_DIR}/pf-pitr-gw.log" 2>&1 &
  PF_PIDS+=("$!")
  kubectl -n "${NS}" port-forward "svc/rustfs" 19000:9000 >"${WORK_DIR}/pf-pitr-s3.log" 2>&1 &
  PF_PIDS+=("$!")
  sleep 3
}

run_pre_disaster_and_corrupt() {
  start_port_forwards
  CLUSTER_PWD="${CLUSTER_PWD}" S3_ACCESS_KEY="${S3_ACCESS_KEY}" S3_SECRET_KEY="${S3_SECRET_KEY}" \
  python3 - "${WORK_DIR}/ca.crt" "${WORK_DIR}/pitr-state.json" \
    "${S3_BUCKET}" "${S3_PREFIX}" "${CLUSTER_ID}" <<'PY'
import datetime
import hashlib
import hmac
import json
import os
import socket
import ssl
import sys
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

password = os.environ["CLUSTER_PWD"]
ak = os.environ["S3_ACCESS_KEY"]
sk = os.environ["S3_SECRET_KEY"]
ca_file, state_file, bucket, prefix, cluster_id = sys.argv[1:6]

def send_cmd(sock, *parts):
    buf = f"*{len(parts)}\r\n".encode()
    for p in parts:
        b = p.encode("utf-8")
        buf += f"${len(b)}\r\n".encode() + b + b"\r\n"
    sock.sendall(buf)

def read_line(f):
    line = f.readline()
    if not line:
        raise EOFError("unexpected EOF reading RESP line")
    return line.rstrip(b"\r\n").decode("utf-8", errors="replace")

def read_resp(f):
    line = read_line(f)
    p, body = line[0], line[1:]
    if p in ("+", "-", ":"):
        return p + body
    if p == "$":
        length = int(body)
        if length < 0:
            return None
        data = f.read(length)
        f.read(2)
        return data.decode("utf-8", errors="replace")
    raise AssertionError(f"Unexpected RESP line: {line!r}")

def cmd(sock, f, *parts):
    send_cmd(sock, *parts)
    return read_resp(f)

def sign(key, msg):
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()

def s3_list_keys(list_prefix):
    now = datetime.datetime.now(datetime.timezone.utc)
    amz_date = now.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = now.strftime("%Y%m%d")
    region = "us-east-1"
    host = "127.0.0.1:19000"
    canonical_uri = f"/{bucket}"
    canonical_qs = f"list-type=2&prefix={urllib.parse.quote(list_prefix, safe='')}"
    payload_hash = hashlib.sha256(b"").hexdigest()
    canonical_headers = f"host:{host}\nx-amz-content-sha256:{payload_hash}\nx-amz-date:{amz_date}\n"
    signed_headers = "host;x-amz-content-sha256;x-amz-date"
    canonical_req = f"GET\n{canonical_uri}\n{canonical_qs}\n{canonical_headers}\n{signed_headers}\n{payload_hash}"
    scope = f"{date_stamp}/{region}/s3/aws4_request"
    string_to_sign = f"AWS4-HMAC-SHA256\n{amz_date}\n{scope}\n{hashlib.sha256(canonical_req.encode()).hexdigest()}"
    k_date = sign(("AWS4" + sk).encode("utf-8"), date_stamp)
    k_region = sign(k_date, region)
    k_service = sign(k_region, "s3")
    k_signing = sign(k_service, "aws4_request")
    sig = hmac.new(k_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()
    auth = f"AWS4-HMAC-SHA256 Credential={ak}/{scope}, SignedHeaders={signed_headers}, Signature={sig}"
    req = urllib.request.Request(
        f"http://{host}{canonical_uri}?{canonical_qs}",
        headers={
            "Host": host,
            "x-amz-date": amz_date,
            "x-amz-content-sha256": payload_hash,
            "Authorization": auth,
        },
        method="GET",
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        xml_bytes = resp.read()
    root = ET.fromstring(xml_bytes)
    keys = []
    for elem in root.iter():
        if elem.tag.endswith("Key") and elem.text:
            keys.append(elem.text)
    return keys

ctx = ssl.create_default_context(cafile=ca_file)
last_err = None
for attempt in range(1, 16):
    try:
        with socket.create_connection(("127.0.0.1", 16390), timeout=5) as raw:
            with ctx.wrap_socket(raw, server_hostname="localhost") as s:
                s.settimeout(20)
                f = s.makefile("rb")
                assert cmd(s, f, "AUTH", password) == "+OK"
                assert cmd(s, f, "PING") == "+PONG"

                info_pitr = cmd(s, f, "INFO", "pitr")
                assert "cluster_pitr_enabled:1" in info_pitr, info_pitr
                assert "cluster_pitr_backend:s3" in info_pitr, info_pitr
                assert f"cluster_pitr_cluster_id:{cluster_id}" in info_pitr, info_pitr

                expected = {}
                # Batch 1: 16 keys + 4-key cross-region MSET (20 keys total)
                for i in range(16):
                    k, v = f"b1:k{i}", f"base-val-{i}"
                    assert cmd(s, f, "SET", k, v) == "+OK"
                    expected[k] = v
                assert cmd(s, f, "MSET",
                           "b1:cross:0", "cx-0",
                           "b1:cross:1", "cx-1",
                           "b1:cross:2", "cx-2",
                           "b1:cross:3", "cx-3") == "+OK"
                for i in range(4):
                    expected[f"b1:cross:{i}"] = f"cx-{i}"

                # Consistent snapshot to real RustFS S3
                bgsave = cmd(s, f, "BGSAVE")
                assert bgsave.startswith("+"), f"Unexpected BGSAVE reply: {bgsave!r}"

                snap_prefix = f"{prefix}clusters/{cluster_id}/snapshots/"
                snap_keys = []
                for _ in range(40):
                    snap_keys = s3_list_keys(snap_prefix)
                    if (any(k.endswith("/cluster-manifest.json") for k in snap_keys)
                            and any(k.endswith("/regions/r1/checkpoint.snap") for k in snap_keys)
                            and any(k.endswith("/regions/r2/checkpoint.snap") for k in snap_keys)):
                        break
                    time.sleep(0.5)
                assert any(k.endswith("/cluster-manifest.json") for k in snap_keys), f"Missing cluster-manifest.json in RustFS: {snap_keys}"
                assert any(k.endswith("/regions/r1/checkpoint.snap") for k in snap_keys), f"Missing r1 snapshot in RustFS: {snap_keys}"
                assert any(k.endswith("/regions/r2/checkpoint.snap") for k in snap_keys), f"Missing r2 snapshot in RustFS: {snap_keys}"
                print(f"[helm-cluster-pitr-e2e] OK: Verified consistent snapshot + cluster-manifest.json in real RustFS ({len(snap_keys)} objects)")

                # Batch 2: post-snapshot incremental writes + overwrites + cross-region MSET
                for i in range(8):
                    k, v = f"b2:k{i}", f"inc-val-{i}"
                    assert cmd(s, f, "SET", k, v) == "+OK"
                    expected[k] = v
                for i in range(4):
                    k, v = f"b1:k{i}", f"updated-base-{i}"
                    assert cmd(s, f, "SET", k, v) == "+OK"
                    expected[k] = v
                assert cmd(s, f, "MSET",
                           "b2:cross:0", "inc-cx-0",
                           "b2:cross:1", "inc-cx-1") == "+OK"
                expected["b2:cross:0"] = "inc-cx-0"
                expected["b2:cross:1"] = "inc-cx-1"

                # Flush commit logs & metadata decisions to RustFS and anchor exact T_good via CLUSTER.TSO
                flush1 = cmd(s, f, "CLUSTER.PITR.FLUSH")
                assert flush1 and flush1.startswith("OK "), f"Unexpected CLUSTER.PITR.FLUSH reply: {flush1!r}"
                t_good = int(cmd(s, f, "CLUSTER.TSO"))
                assert t_good > 0

                # Verify real .clog and .mlog objects exist in RustFS S3
                wal_keys = s3_list_keys(f"{prefix}clusters/{cluster_id}/wal/")
                meta_keys = s3_list_keys(f"{prefix}clusters/{cluster_id}/metadata/")
                assert any(k.endswith(".clog.meta.json") for k in wal_keys), f"Missing archived .clog in RustFS: {wal_keys}"
                assert any(k.endswith(".mlog.meta.json") for k in meta_keys), f"Missing archived .mlog in RustFS: {meta_keys}"
                print(f"[helm-cluster-pitr-e2e] OK: Anchored T_good={t_good} (wal_objs={len(wal_keys)}, meta_objs={len(meta_keys)})")

                # Inject catastrophe AFTER T_good
                for k in ("b1:k4", "b1:k5", "b1:cross:0", "b2:k0", "b2:k1", "b2:cross:0"):
                    cmd(s, f, "DEL", k)
                for k in ("b1:k0", "b1:k1", "b2:k2", "b1:cross:3"):
                    assert cmd(s, f, "SET", k, "CORRUPTED") == "+OK"
                for i in range(3):
                    assert cmd(s, f, "SET", f"disaster:{i}", f"poison-{i}") == "+OK"

                flush2 = cmd(s, f, "CLUSTER.PITR.FLUSH")
                assert flush2 and flush2.startswith("OK "), f"Post-disaster flush failed: {flush2!r}"
                assert cmd(s, f, "GET", "b1:k0") == "CORRUPTED"
                assert cmd(s, f, "GET", "disaster:0") == "poison-0"
                assert cmd(s, f, "GET", "b1:k4") is None

                with open(state_file, "w", encoding="utf-8") as out_f:
                    json.dump({"t_good": t_good, "expected": expected}, out_f)
                print(f"[helm-cluster-pitr-e2e] OK: Disaster injected and confirmed on live cluster (expected_keys={len(expected)})")
                sys.exit(0)
    except Exception as exc:
        last_err = exc
        print(f"[helm-cluster-pitr-e2e] pre-disaster attempt {attempt}/15 error: {exc}", file=sys.stderr)
        time.sleep(2)

raise SystemExit(f"[helm-cluster-pitr-e2e] FAILED pre-disaster phase: {last_err}")
PY
  cleanup_pf
}

run_offline_restore_job() {
  local t_good
  t_good="$(python3 -c "import json; print(json.load(open('${WORK_DIR}/pitr-state.json'))['t_good'])")"
  echo "[helm-cluster-pitr-e2e] 5/7 Scaling gateway=0 and storage=0 for clean offline restore to T_good=${t_good}"
  kubectl -n "${NS}" scale deploy "${RELEASE}-tiering-kv-gateway" --replicas=0
  kubectl -n "${NS}" scale sts "${RELEASE}-tiering-kv-storage" --replicas=0
  # v7.3.3 M5-P2-06：移除 || true 并严格断言目标 Pod 均已彻底终止，防带活进程覆写数据目录
  kubectl -n "${NS}" wait --for=delete pod -l "app.kubernetes.io/component=gateway" --timeout=90s
  kubectl -n "${NS}" wait --for=delete pod -l "app.kubernetes.io/component=storage" --timeout=90s
  local alive_gw alive_st
  alive_gw="$(kubectl -n "${NS}" get pod -l "app.kubernetes.io/component=gateway" --no-headers 2>/dev/null | wc -l | tr -d ' ')"
  alive_st="$(kubectl -n "${NS}" get pod -l "app.kubernetes.io/component=storage" --no-headers 2>/dev/null | wc -l | tr -d ' ')"
  if [[ "${alive_gw}" != "0" || "${alive_st}" != "0" ]]; then
    echo "ERROR: gateway (${alive_gw}) or storage (${alive_st}) pods still running before offline restore" >&2
    exit 1
  fi

  kubectl -n "${NS}" delete job tkp-pitr-restore --ignore-not-found=true
  kubectl -n "${NS}" apply -f - <<EOF
apiVersion: batch/v1
kind: Job
metadata:
  name: tkp-pitr-restore
spec:
  backoffLimit: 0
  template:
    spec:
      restartPolicy: Never
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001
        runAsGroup: 10001
        fsGroup: 10001
      containers:
        - name: restore
          image: "ghcr.io/holylaw7/tiering-kv:${TAG}"
          imagePullPolicy: Never
          command:
            - java
            - -XX:+UseSerialGC
            - -Xms64m
            - -Xmx160m
            - -cp
            - /app/tiering-kv.jar
            - io.tieringkv.runtime.ClusterPitrRestoreCli
            - --cluster-id
            - "${CLUSTER_ID}"
            - --backend
            - s3
            - --s3-endpoint
            - "http://rustfs:9000"
            - --s3-region
            - us-east-1
            - --s3-bucket
            - "${S3_BUCKET}"
            - --s3-prefix
            - "${S3_PREFIX}"
            - --s3-path-style
            - "true"
            - --target-ts
            - "${t_good}"
            - --output-dir
            - /restore-out
            - --region-dir
            - r1=/restore/r1
            - --region-dir
            - r2=/restore/r2
            - --force-clean
          env:
            - name: TIERING_CLUSTER_PITR_S3_ACCESS_KEY
              valueFrom:
                secretKeyRef:
                  name: "${S3_SECRET}"
                  key: access-key
            - name: TIERING_CLUSTER_PITR_S3_SECRET_KEY
              valueFrom:
                secretKeyRef:
                  name: "${S3_SECRET}"
                  key: secret-key
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
            capabilities:
              drop: ["ALL"]
          volumeMounts:
            - name: r1-data
              mountPath: /restore/r1
            - name: r2-data
              mountPath: /restore/r2
            - name: restore-out
              mountPath: /restore-out
            - name: logs
              mountPath: /app/logs
            - name: tmp
              mountPath: /tmp
      volumes:
        - name: r1-data
          persistentVolumeClaim:
            claimName: "data-${RELEASE}-tiering-kv-storage-0"
        - name: r2-data
          persistentVolumeClaim:
            claimName: "data-${RELEASE}-tiering-kv-storage-1"
        - name: restore-out
          emptyDir: {}
        - name: logs
          emptyDir: {}
        - name: tmp
          emptyDir: {}
EOF

  kubectl -n "${NS}" wait --for=condition=complete job/tkp-pitr-restore --timeout=120s
  local report_json
  report_json="$(kubectl -n "${NS}" logs job/tkp-pitr-restore)"
  echo "${report_json}"
  python3 - "${report_json}" "${t_good}" <<'PY'
import json
import sys

raw = sys.argv[1]
t_good = int(sys.argv[2])
start = raw.find('{\n  "clusterId"')
if start < 0:
    start = raw.rfind("\n{")
assert start >= 0, f"Restore report JSON not found in job output: {raw!r}"
report = json.loads(raw[start:])
assert report["targetTs"] == t_good, report
assert report["rejectedPartialTxns"] == 0, report
assert report["appliedTxns"] >= 10, report
assert len(report["regions"]) == 2, report
print(f"[helm-cluster-pitr-e2e] OK: Restore Job completed cleanly (appliedTxns={report['appliedTxns']}, regions=2)")
PY

  kubectl -n "${NS}" delete job tkp-pitr-restore --ignore-not-found=true
  kubectl -n "${NS}" scale sts "${RELEASE}-tiering-kv-storage" --replicas=2
  kubectl -n "${NS}" rollout status sts/"${RELEASE}-tiering-kv-storage" --timeout=180s
  kubectl -n "${NS}" scale deploy "${RELEASE}-tiering-kv-gateway" --replicas=1
  kubectl -n "${NS}" rollout status deploy/"${RELEASE}-tiering-kv-gateway" --timeout=180s
}

verify_post_restore() {
  start_port_forwards
  CLUSTER_PWD="${CLUSTER_PWD}" python3 - "${WORK_DIR}/ca.crt" "${WORK_DIR}/pitr-state.json" <<'PY'
import json
import os
import socket
import ssl
import sys
import time

password = os.environ["CLUSTER_PWD"]
ca_file, state_file = sys.argv[1:3]
state = json.load(open(state_file, encoding="utf-8"))
expected = state["expected"]

def send_cmd(sock, *parts):
    buf = f"*{len(parts)}\r\n".encode()
    for p in parts:
        b = p.encode("utf-8")
        buf += f"${len(b)}\r\n".encode() + b + b"\r\n"
    sock.sendall(buf)

def read_line(f):
    line = f.readline()
    if not line:
        raise EOFError("unexpected EOF reading RESP line")
    return line.rstrip(b"\r\n").decode("utf-8", errors="replace")

def read_resp(f):
    line = read_line(f)
    p, body = line[0], line[1:]
    if p in ("+", "-", ":"):
        return p + body
    if p == "$":
        length = int(body)
        if length < 0:
            return None
        data = f.read(length)
        f.read(2)
        return data.decode("utf-8", errors="replace")
    raise AssertionError(f"Unexpected RESP line: {line!r}")

def cmd(sock, f, *parts):
    send_cmd(sock, *parts)
    return read_resp(f)

ctx = ssl.create_default_context(cafile=ca_file)
last_err = None
for attempt in range(1, 16):
    try:
        with socket.create_connection(("127.0.0.1", 16390), timeout=5) as raw:
            with ctx.wrap_socket(raw, server_hostname="localhost") as s:
                s.settimeout(15)
                f = s.makefile("rb")
                assert cmd(s, f, "AUTH", password) == "+OK"
                dbsize = cmd(s, f, "DBSIZE")
                assert dbsize == f":{len(expected)}", f"Expected DBSIZE :{len(expected)}, got {dbsize!r}"
                for k, v in expected.items():
                    got = cmd(s, f, "GET", k)
                    assert got == v, f"Restored key {k!r} mismatch: expected={v!r}, got={got!r}"
                for i in range(3):
                    poison = cmd(s, f, "GET", f"disaster:{i}")
                    assert poison is None, f"Post-disaster key disaster:{i} leaked: {poison!r}"
                # Verify live writes continue normally after recovery
                assert cmd(s, f, "SET", "post-restore:ok", "alive") == "+OK"
                assert cmd(s, f, "GET", "post-restore:ok") == "alive"
                print(f"[helm-cluster-pitr-e2e] OK: 100% exact cross-region PITR state verified ({len(expected)}/{len(expected)} keys, 0 poison keys)")
                sys.exit(0)
    except Exception as exc:
        last_err = exc
        print(f"[helm-cluster-pitr-e2e] post-restore attempt {attempt}/15 error: {exc}", file=sys.stderr)
        time.sleep(2)

raise SystemExit(f"[helm-cluster-pitr-e2e] FAILED post-restore verification: {last_err}")
PY
  cleanup_pf
}

case "${1:-run}" in
  run)
    echo "[helm-cluster-pitr-e2e] 1/7 Creating namespace ${NS} & deploying real RustFS S3"
    kubectl create namespace "${NS}" --dry-run=client -o yaml | kubectl apply -f -
    deploy_rustfs

    echo "[helm-cluster-pitr-e2e] 2/7 Generating Gateway TLS Secret & external S3 Secret"
    generate_secrets

    echo "[helm-cluster-pitr-e2e] 3/7 Installing Helm chart (${RELEASE}) with mode=cluster + real PVCs + RustFS PITR"
    SECRETS_VALUES="${WORK_DIR}/helm-pitr-secrets.yaml"
    umask 077
    cat > "${SECRETS_VALUES}" <<SECEOF
tieringKv:
  auth:
    password: "${CLUSTER_PWD}"
SECEOF
    chmod 600 "${SECRETS_VALUES}"
    umask 022

    helm install "${RELEASE}" deploy/helm/tiering-kv \
      -n "${NS}" \
      --wait --timeout 5m \
      -f "${SECRETS_VALUES}" \
      --set global.imagePullPolicy=Never \
      --set "tieringKv.image.tag=${TAG}" \
      --set "tieringKv.mode=cluster" \
      --set "tieringKv.cluster.metadataReplicas=1" \
      --set "tieringKv.cluster.storageReplicas=2" \
      --set "tieringKv.cluster.gatewayReplicas=1" \
      --set "tieringKv.cluster.pdbMinAvailable=1" \
      --set "tieringKv.cluster.metadataStorageSize=256Mi" \
      --set "tieringKv.cluster.storageSize=256Mi" \
      --set "tieringKv.persistence.enabled=true" \
      --set "tieringKv.javaOpts=-XX:+UseSerialGC -Xms64m -Xmx160m" \
      --set "tieringKv.resources.requests.cpu=50m" \
      --set "tieringKv.resources.requests.memory=128Mi" \
      --set "tieringKv.resources.limits.cpu=500m" \
      --set "tieringKv.resources.limits.memory=320Mi" \
      --set "tieringKv.tls.enabled=true" \
      --set "tieringKv.tls.existingSecret=${TLS_SECRET}" \
      --set "tieringKv.auth.enabled=true" \
      --set "tieringKv.cluster.pitr.enabled=true" \
      --set "tieringKv.cluster.pitr.clusterId=${CLUSTER_ID}" \
      --set "tieringKv.cluster.pitr.backend=s3" \
      --set "tieringKv.cluster.pitr.s3.endpoint=http://rustfs:9000" \
      --set "tieringKv.cluster.pitr.s3.region=us-east-1" \
      --set "tieringKv.cluster.pitr.s3.bucket=${S3_BUCKET}" \
      --set "tieringKv.cluster.pitr.s3.prefix=${S3_PREFIX}" \
      --set "tieringKv.cluster.pitr.s3.pathStyle=true" \
      --set "tieringKv.cluster.pitr.s3.autoCreateBucket=true" \
      --set "tieringKv.cluster.pitr.s3.existingSecret=${S3_SECRET}" \
      --set "consoleServer.enabled=false" \
      --set "consoleWeb.enabled=false"

    echo "[helm-cluster-pitr-e2e] 4/7 Running Batch 1 -> BGSAVE -> Batch 2 -> T_good -> Disaster injection"
    run_pre_disaster_and_corrupt

    run_offline_restore_job

    echo "[helm-cluster-pitr-e2e] 6/7 Verifying 100% exact cross-region restored state via TLS+AUTH"
    verify_post_restore

    echo "[helm-cluster-pitr-e2e] 7/7 Uninstalling release and asserting zero leftover pods"
    helm uninstall "${RELEASE}" -n "${NS}" --wait
    kubectl -n "${NS}" wait --for=delete pod -l "app.kubernetes.io/instance=${RELEASE}" --timeout=60s || true
    remaining="$(kubectl -n "${NS}" get pods -l "app.kubernetes.io/instance=${RELEASE}" --no-headers | wc -l | tr -d ' ')"
    test "${remaining}" = "0"
    echo "[helm-cluster-pitr-e2e] ALL 7 STAGES PASSED!"
    ;;
  cleanup)
    cleanup_all
    kind delete cluster --name "${CLUSTER}" || true
    ;;
  *)
    echo "Usage: $0 [run|cleanup]" >&2
    exit 1
    ;;
esac
