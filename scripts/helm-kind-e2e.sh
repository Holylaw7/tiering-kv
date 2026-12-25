#!/usr/bin/env bash
set -Eeuo pipefail
cd "$(dirname "$0")/.."

# Wave 5A-2 + Wave 6B（ADR-0381 / ADR-0383 / ADR-0384）：真实 kind 集群 Helm Chart 全生命周期 E2E
# 验收闭环：
#   1. 在隔离命名空间部署真实 MySQL 8，并用 OpenSSL 生成临时自签 CA + PKCS#8 服务端证书 Secret；
#   2. 执行真实 helm install（prod profile + readOnlyRootFilesystem + PVC 备份持久化 + NetworkPolicy
#      + 数据面 TLS & AUTH + 控制面最小权限 CA 挂载）；
#      注：kind 默认 CNI（kindnet）仅校验并接纳 NetworkPolicy 资源，不执行 L3/L4 数据面阻断，
#      防火墙隔离策略由 helm-and-observability-lint 静态断言与生产 CNI（Cilium/Calico）共同保障。
#   3. 实测明文 TCP 拒连、TLS 未认证返回 -NOAUTH、错密返回 -WRONGPASS、TLS+AUTH 读写/BGSAVE/INFO、
#      console-server 最小权限挂载（有 ca.crt、无 tls.key）、POST /api/v1/instances/{id}/probe 返回 ONLINE、
#      SSE 实时流（X-Accel-Buffering: no）与匿名访问拦截；
#   4. 执行真实 helm upgrade --wait 滚动更新 Wave 4 参数，确认零数据丢失且 TLS/AUTH 与新参数生效；
#   5. 执行 helm uninstall --wait 干净卸载。

CLUSTER="${TIERINGKV_HELM_KIND_CLUSTER:-tiering-kv-helm}"
NS="tiering-kv-helm"
RELEASE="tk"
TAG="${TIERINGKV_HELM_E2E_TAG:-helm-e2e}"
MYSQL_PWD="HelmE2eMysql!2026"
JWT_SECRET="HelmE2eJwtSecretKeyAtLeast32CharactersLong!2026"
ADMIN_PWD="HelmE2eAdmin!2026"
DATA_PWD="HelmE2eDataPlane!2026"
TLS_SECRET="tk-tls-secret"
# 32 字节 AES-256-GCM 密钥（Base64）
ENC_KEY="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
TLS_DIR=""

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
  if [[ -n "${TLS_DIR}" && -d "${TLS_DIR}" ]]; then
    rm -rf "${TLS_DIR}"
  fi
}

dump_diagnostics() {
  echo "=== Helm kind E2E Diagnostics ===" >&2
  helm -n "${NS}" list >&2 || true
  kubectl -n "${NS}" get all,pvc,cm,secret,netpol >&2 || true
  kubectl -n "${NS}" get events --sort-by=.metadata.creationTimestamp >&2 || true
  for comp in core console-server console-web; do
    echo "--- logs ${comp} ---" >&2
    kubectl -n "${NS}" logs -l "app.kubernetes.io/component=${comp}" --tail=120 >&2 || true
  done
}

trap dump_diagnostics ERR
trap cleanup_all EXIT INT TERM

generate_tls_secret() {
  TLS_DIR="$(mktemp -d)"
  # 生成符合 RFC 5280 / Python 3.13 VERIFY_X509_STRICT 的自签 CA（RSA 2048 + basicConstraints + keyUsage）
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "${TLS_DIR}/ca.key" 2>/dev/null
  openssl req -x509 -new -nodes -key "${TLS_DIR}/ca.key" -sha256 -days 2 \
    -subj "/CN=Tiering-KV-Helm-E2E-CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -addext "subjectKeyIdentifier=hash" \
    -out "${TLS_DIR}/ca.crt"

  # 生成 PKCS#8 服务端私钥（Netty JDK SSL 必须 PKCS#8）与含完整集群 Service + localhost SAN 的证书
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "${TLS_DIR}/tls.key" 2>/dev/null
  openssl req -new -key "${TLS_DIR}/tls.key" \
    -subj "/CN=${RELEASE}-tiering-kv-core" -out "${TLS_DIR}/server.csr"
  cat > "${TLS_DIR}/server.ext" <<EOF
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:${RELEASE}-tiering-kv-core,DNS:${RELEASE}-tiering-kv-core.${NS}.svc,DNS:${RELEASE}-tiering-kv-core.${NS}.svc.cluster.local,DNS:localhost,IP:127.0.0.1
EOF
  openssl x509 -req -in "${TLS_DIR}/server.csr" -CA "${TLS_DIR}/ca.crt" -CAkey "${TLS_DIR}/ca.key" \
    -CAcreateserial -out "${TLS_DIR}/tls.crt" -days 2 -sha256 -extfile "${TLS_DIR}/server.ext" 2>/dev/null

  kubectl -n "${NS}" create secret generic "${TLS_SECRET}" \
    --from-file=tls.crt="${TLS_DIR}/tls.crt" \
    --from-file=tls.key="${TLS_DIR}/tls.key" \
    --from-file=ca.crt="${TLS_DIR}/ca.crt" \
    --dry-run=client -o yaml | kubectl apply -f -
  echo "[helm-e2e] OK: Generated ephemeral CA + PKCS#8 TLS Secret (${TLS_SECRET})"
}

smoke_stack() {
  local expected_val="$1"
  local expected_hb="$2"
  cleanup_pf
  kubectl -n "${NS}" port-forward "svc/${RELEASE}-tiering-kv-core" 16379:6379 >"${TLS_DIR}/pf-helm-core.log" 2>&1 &
  PF_PIDS+=("$!")
  kubectl -n "${NS}" port-forward "svc/${RELEASE}-tiering-kv-console-server" 18080:8080 >"${TLS_DIR}/pf-helm-api.log" 2>&1 &
  PF_PIDS+=("$!")
  kubectl -n "${NS}" port-forward "svc/${RELEASE}-tiering-kv-console-web" 18081:80 >"${TLS_DIR}/pf-helm-web.log" 2>&1 &
  PF_PIDS+=("$!")
  sleep 3

  ADMIN_PWD="${ADMIN_PWD}" DATA_PWD="${DATA_PWD}" python3 - "${TLS_DIR}/ca.crt" "${expected_val}" "${expected_hb}" <<'PY'
import json
import os
import socket
import ssl
import sys
import urllib.error
import urllib.request

admin_pwd = os.environ["ADMIN_PWD"]
data_pwd = os.environ["DATA_PWD"]
ca_file = sys.argv[1]
expected_val = sys.argv[2]
expected_hb = int(sys.argv[3])

def resp_cmd(sock, *parts):
    buf = f"*{len(parts)}\r\n".encode()
    for p in parts:
        b = p.encode()
        buf += f"${len(b)}\r\n".encode() + b + b"\r\n"
    sock.sendall(buf)
    sock.settimeout(5)
    data = sock.recv(16384)
    return data.decode("utf-8", errors="replace")

# 1a. Plaintext TCP against TLS-enabled data plane MUST fail (never return +PONG)
plain_ok = False
try:
    with socket.create_connection(("127.0.0.1", 16379), timeout=3) as plain:
        reply = resp_cmd(plain, "PING")
        if "+PONG" in reply:
            plain_ok = True
except OSError:
    plain_ok = False
assert not plain_ok, "Plaintext TCP unexpectedly received +PONG from TLS-enabled Tiering-KV"

# 1b. Real TLS handshake verifying custom CA + hostname (localhost SAN) & AUTH barrier
ctx = ssl.create_default_context(cafile=ca_file)
with socket.create_connection(("127.0.0.1", 16379), timeout=5) as raw:
    with ctx.wrap_socket(raw, server_hostname="localhost") as s:
        unauth = resp_cmd(s, "PING")
        assert unauth.startswith("-NOAUTH"), f"Expected -NOAUTH before AUTH, got: {unauth!r}"
        wrong = resp_cmd(s, "AUTH", "wrong-secret")
        assert wrong.startswith("-WRONGPASS"), f"Expected -WRONGPASS on bad password, got: {wrong!r}"
        auth_ok = resp_cmd(s, "AUTH", data_pwd)
        assert auth_ok.startswith("+OK"), f"Expected +OK on valid AUTH, got: {auth_ok!r}"
        if expected_val == "init":
            assert "+OK" in resp_cmd(s, "SET", "helm:e2e:key", "ok-v1")
            expected_val = "ok-v1"
        get_reply = resp_cmd(s, "GET", "helm:e2e:key")
        assert expected_val in get_reply, f"Unexpected GET reply: {get_reply!r}"
        bgsave_reply = resp_cmd(s, "BGSAVE")
        assert bgsave_reply.startswith("+"), f"Unexpected BGSAVE reply: {bgsave_reply!r}"
        info_reply = resp_cmd(s, "INFO", "server")
        assert "io_transport:" in info_reply, f"Missing io_transport in INFO server: {info_reply[:300]!r}"
print("[helm-e2e] OK: Real TLS (CA + SAN) + AUTH (-NOAUTH/-WRONGPASS/+OK) + SET/GET/BGSAVE/INFO")

# 2. Console Web Nginx security headers & Console Server Swagger/Actuator anonymous block
with urllib.request.urlopen("http://127.0.0.1:18081/", timeout=10) as r:
    assert r.status == 200
    assert r.headers.get("Content-Security-Policy"), "Missing CSP header on console-web"

for blocked in ("/v3/api-docs", "/actuator/prometheus"):
    try:
        urllib.request.urlopen(f"http://127.0.0.1:18080{blocked}", timeout=5)
        raise AssertionError(f"Expected {blocked} to be blocked anonymously")
    except urllib.error.HTTPError as e:
        assert e.code in (401, 403, 404), f"Unexpected status {e.code} for {blocked}"
print("[helm-e2e] OK: CSP header present & /v3/api-docs, /actuator/prometheus blocked on console-server")

# 3. Console API login + bootstrapped TLS/AUTH instance verification + live probe + SSE stream
login_req = urllib.request.Request(
    "http://127.0.0.1:18081/api/v1/auth/login",
    data=json.dumps({"username": "admin", "password": admin_pwd}).encode("utf-8"),
    headers={"Content-Type": "application/json"},
    method="POST",
)
with urllib.request.urlopen(login_req, timeout=10) as r:
    body = json.loads(r.read().decode("utf-8"))
    token = body["data"]["token"]

inst_req = urllib.request.Request(
    "http://127.0.0.1:18081/api/v1/instances",
    headers={"Authorization": f"Bearer {token}"},
)
with urllib.request.urlopen(inst_req, timeout=10) as r:
    instances = json.loads(r.read().decode("utf-8"))["data"]
    assert len(instances) >= 1, f"Expected >= 1 bootstrapped instance, got {instances}"
    inst = instances[0]
    inst_id = inst["id"]
    assert inst.get("tlsEnabled") is True, f"Expected tlsEnabled=true, got {inst}"
    assert inst.get("tlsVerifyHostname") is True, f"Expected tlsVerifyHostname=true, got {inst}"
    assert inst.get("hasTlsCaCert") is True, f"Expected hasTlsCaCert=true, got {inst}"
    assert inst.get("hasPassword") is True, f"Expected hasPassword=true, got {inst}"

# 4. Trigger live Console -> Data-Plane TLS + CA + AUTH probe
probe_req = urllib.request.Request(
    f"http://127.0.0.1:18081/api/v1/instances/{inst_id}/probe",
    data=b"",
    headers={"Authorization": f"Bearer {token}"},
    method="POST",
)
with urllib.request.urlopen(probe_req, timeout=15) as r:
    probe_body = json.loads(r.read().decode("utf-8"))["data"]
    assert probe_body.get("status") == "UP", f"Expected UP from TLS+AUTH probe, got {probe_body}"
    assert probe_body.get("version"), f"Expected non-empty version from TLS+AUTH probe, got {probe_body}"
print(f"[helm-e2e] OK: Console Server live TLS+CA+AUTH probe succeeded (instanceId={inst_id}, status=UP, version={probe_body.get('version')})")

sse_req = urllib.request.Request(
    f"http://127.0.0.1:18081/api/v1/stream/dashboard?instanceId={inst_id}",
    headers={"Authorization": f"Bearer {token}", "Accept": "text/event-stream"},
)
with urllib.request.urlopen(sse_req, timeout=15) as r:
    assert r.status == 200
    assert (r.headers.get("X-Accel-Buffering") or "").lower() == "no", \
        f"Missing X-Accel-Buffering: no header: {dict(r.headers)}"
    got_data = False
    connected_payload = None
    for _ in range(30):
        line = r.readline()
        if not line:
            break
        if line.startswith(b"data:"):
            got_data = True
            connected_payload = json.loads(line[len(b"data:"):].decode("utf-8").strip())
            break
    assert got_data and connected_payload is not None, "Did not receive initial SSE data frame"
    assert connected_payload.get("heartbeatMs") == expected_hb, \
        f"Unexpected SSE heartbeatMs: {connected_payload}, expected {expected_hb}"
print(f"[helm-e2e] OK: Console login, instanceId={inst_id}, SSE stream with X-Accel-Buffering: no (hb={expected_hb})")
PY
  cleanup_pf
}

case "${1:-run}" in
  run)
    echo "[helm-e2e] 1/5 Deploying MySQL 8 & generating ephemeral TLS Secret in namespace ${NS}"
    kubectl create namespace "${NS}" --dry-run=client -o yaml | kubectl apply -f -
    generate_tls_secret
    kubectl -n "${NS}" apply -f - <<YAML
apiVersion: apps/v1
kind: Deployment
metadata:
  name: tiering-kv-mysql
spec:
  replicas: 1
  selector:
    matchLabels:
      app: tiering-kv-mysql
  template:
    metadata:
      labels:
        app: tiering-kv-mysql
    spec:
      containers:
        - name: mysql
          image: mysql:8.0
          args:
            - --character-set-server=utf8mb4
            - --collation-server=utf8mb4_general_ci
          env:
            - name: MYSQL_ROOT_PASSWORD
              value: "${MYSQL_PWD}"
            - name: MYSQL_DATABASE
              value: tiering_console
          ports:
            - containerPort: 3306
          readinessProbe:
            exec:
              command: ["sh", "-c", "MYSQL_PWD=\"\$MYSQL_ROOT_PASSWORD\" mysqladmin ping -h 127.0.0.1 -uroot"]
            initialDelaySeconds: 10
            periodSeconds: 5
          volumeMounts:
            - name: data
              mountPath: /var/lib/mysql
      volumes:
        - name: data
          emptyDir: {}
---
apiVersion: v1
kind: Service
metadata:
  name: tiering-kv-mysql
spec:
  selector:
    app: tiering-kv-mysql
  ports:
    - port: 3306
      targetPort: 3306
YAML
    kubectl -n "${NS}" rollout status deployment/tiering-kv-mysql --timeout=180s

    echo "[helm-e2e] 2/5 Installing Helm chart (${RELEASE}) with prod guard, TLS/AUTH, backup PVC & NetworkPolicy"
    # v7.3.3 M5-P2-09：敏感凭据写入 0600 临时 values 文件经 -f 传入，严禁经 --set 暴露在进程 argv
    SECRETS_VALUES="${TLS_DIR}/helm-secrets.yaml"
    umask 077
    cat > "${SECRETS_VALUES}" <<SECEOF
tieringKv:
  auth:
    password: "${DATA_PWD}"
consoleServer:
  database:
    password: "${MYSQL_PWD}"
  security:
    jwtSecret: "${JWT_SECRET}"
    adminPassword: "${ADMIN_PWD}"
    encryptionKey: "${ENC_KEY}"
SECEOF
    chmod 600 "${SECRETS_VALUES}"
    umask 022

    helm install "${RELEASE}" deploy/helm/tiering-kv \
      -n "${NS}" \
      --wait --timeout 5m \
      -f "${SECRETS_VALUES}" \
      --set global.imagePullPolicy=Never \
      --set "tieringKv.image.tag=${TAG}" \
      --set "tieringKv.persistence.size=1Gi" \
      --set "tieringKv.resources.requests.memory=256Mi" \
      --set "tieringKv.resources.limits.memory=768Mi" \
      --set "tieringKv.javaOpts=-XX:+UseZGC --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow -Xmx512m" \
      --set "tieringKv.tls.enabled=true" \
      --set "tieringKv.tls.existingSecret=${TLS_SECRET}" \
      --set "tieringKv.tls.verifyHostname=true" \
      --set "tieringKv.auth.enabled=true" \
      --set "consoleServer.image.tag=${TAG}" \
      --set "consoleServer.springProfilesActive=prod" \
      --set "consoleServer.security.requireEncryptionInProd=true" \
      --set "consoleServer.backup.persistence.enabled=true" \
      --set "consoleServer.backup.persistence.size=1Gi" \
      --set "consoleServer.resources.requests.memory=256Mi" \
      --set "consoleServer.resources.limits.memory=768Mi" \
      --set "consoleWeb.image.tag=${TAG}" \
      --set "networkPolicy.enabled=true"

    # Assert PVC Bound, all 3 NetworkPolicy manifests accepted, and least-privilege CA mount on console-server
    pvc_phase="$(kubectl -n "${NS}" get pvc "${RELEASE}-tiering-kv-console-backups" -o jsonpath='{.status.phase}')"
    test "${pvc_phase}" = "Bound"
    np_count="$(kubectl -n "${NS}" get networkpolicy --no-headers | wc -l | tr -d ' ')"
    test "${np_count}" -ge 3
    kubectl -n "${NS}" exec "deploy/${RELEASE}-tiering-kv-console-server" -- test -f /etc/tiering-kv/tls/ca.crt
    if kubectl -n "${NS}" exec "deploy/${RELEASE}-tiering-kv-console-server" -- test -e /etc/tiering-kv/tls/tls.key; then
      echo "ERROR: console-server must NOT have access to tls.key!" >&2
      exit 1
    fi
    echo "[helm-e2e] OK: Backup PVC Bound, ${np_count} NetworkPolicies accepted & console-server mounts CA only (no tls.key)"

    echo "[helm-e2e] 3/5 Running end-to-end TLS+AUTH RESP + Console CA Probe + SSE smoke"
    smoke_stack "init" "20000"

    echo "[helm-e2e] 4/5 Running helm upgrade --wait with updated Wave 4 stream & JWT cache parameters"
    helm upgrade "${RELEASE}" deploy/helm/tiering-kv \
      -n "${NS}" \
      --reuse-values \
      --wait --timeout 5m \
      --set "consoleServer.stream.heartbeatIntervalMs=15000" \
      --set "consoleServer.security.jwtCache.ttlMs=3000"

    hb_env="$(kubectl -n "${NS}" get deploy "${RELEASE}-tiering-kv-console-server" \
      -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="CONSOLE_STREAM_HEARTBEAT_MS")].value}')"
    jwt_env="$(kubectl -n "${NS}" get deploy "${RELEASE}-tiering-kv-console-server" \
      -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="CONSOLE_JWT_CACHE_TTL_MS")].value}')"
    test "${hb_env}" = "15000"
    test "${jwt_env}" = "3000"
    echo "[helm-e2e] OK: Upgraded env vars active (heartbeat=${hb_env}, jwtCache=${jwt_env})"
    smoke_stack "ok-v1" "15000"

    echo "[helm-e2e] 5/5 Uninstalling Helm release cleanly"
    helm uninstall "${RELEASE}" -n "${NS}" --wait
    kubectl -n "${NS}" wait --for=delete pod -l "app.kubernetes.io/instance=${RELEASE}" --timeout=60s || true
    remaining="$(kubectl -n "${NS}" get pods -l "app.kubernetes.io/instance=${RELEASE}" --no-headers | wc -l | tr -d ' ')"
    test "${remaining}" = "0"
    echo "[helm-e2e] ALL 5 STAGES PASSED!"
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
