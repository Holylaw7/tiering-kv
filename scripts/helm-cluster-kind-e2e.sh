#!/usr/bin/env bash
set -Eeuo pipefail
cd "$(dirname "$0")/.."

# Wave 6B（ADR-0384）：真实 kind 集群 Helm Chart 分布式 mode=cluster 全生命周期 E2E
# 验收闭环：
#   1. 在隔离命名空间生成临时自签 CA + PKCS#8 服务端证书 Secret；
#   2. 执行真实 helm install（tieringKv.mode=cluster, meta=3, storage=2, gateway=1,
#      pdbMinAvailable=1, persistence.enabled=false, Gateway TLS + AUTH, 适配 2-vCPU 紧缩堆）；
#   3. 断言 meta(3/3) + storage(2/2) + gateway(1/1) 与 meta/storage PDB 全部就绪；
#   4. 实测明文拒连、TLS 未认证 -NOAUTH、错密 -WRONGPASS、TLS+AUTH 跨 Region 20 键
#      SET/GET/DBSIZE/BGSAVE/INFO cluster 全部畅通；
#   5. 执行 helm upgrade --wait 在线扩容 gatewayReplicas 1 -> 2，验证零数据丢失与 2/2 就绪；
#   6. 执行 helm uninstall --wait 干净卸载。

CLUSTER="${TIERINGKV_HELM_CLUSTER_KIND:-tiering-kv-helm-cluster}"
NS="tiering-kv-cluster"
RELEASE="tkc"
TAG="${TIERINGKV_HELM_CLUSTER_TAG:-helm-cluster-e2e}"
CLUSTER_PWD="HelmClusterE2e!2026"
TLS_SECRET="tkc-tls-secret"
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
  echo "=== Helm Cluster kind E2E Diagnostics ===" >&2
  helm -n "${NS}" list >&2 || true
  kubectl -n "${NS}" get all,pdb,cm,secret >&2 || true
  kubectl -n "${NS}" get events --sort-by=.metadata.creationTimestamp >&2 || true
  for comp in metadata storage gateway; do
    echo "--- logs ${comp} ---" >&2
    kubectl -n "${NS}" logs -l "app.kubernetes.io/component=${comp}" --tail=80 >&2 || true
  done
}

trap dump_diagnostics ERR
trap cleanup_all EXIT INT TERM

generate_tls_secret() {
  TLS_DIR="$(mktemp -d)"
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "${TLS_DIR}/ca.key" 2>/dev/null
  openssl req -x509 -new -nodes -key "${TLS_DIR}/ca.key" -sha256 -days 2 \
    -subj "/CN=Tiering-KV-Cluster-E2E-CA" \
    -addext "basicConstraints=critical,CA:TRUE" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -addext "subjectKeyIdentifier=hash" \
    -out "${TLS_DIR}/ca.crt"

  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "${TLS_DIR}/tls.key" 2>/dev/null
  openssl req -new -key "${TLS_DIR}/tls.key" \
    -subj "/CN=${RELEASE}-tiering-kv-gateway" -out "${TLS_DIR}/server.csr"
  cat > "${TLS_DIR}/server.ext" <<EOF
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:${RELEASE}-tiering-kv-gateway,DNS:${RELEASE}-tiering-kv-gateway.${NS}.svc,DNS:${RELEASE}-tiering-kv-gateway.${NS}.svc.cluster.local,DNS:localhost,IP:127.0.0.1
EOF
  openssl x509 -req -in "${TLS_DIR}/server.csr" -CA "${TLS_DIR}/ca.crt" -CAkey "${TLS_DIR}/ca.key" \
    -CAcreateserial -out "${TLS_DIR}/tls.crt" -days 2 -sha256 -extfile "${TLS_DIR}/server.ext" 2>/dev/null

  kubectl -n "${NS}" create secret generic "${TLS_SECRET}" \
    --from-file=tls.crt="${TLS_DIR}/tls.crt" \
    --from-file=tls.key="${TLS_DIR}/tls.key" \
    --from-file=ca.crt="${TLS_DIR}/ca.crt" \
    --dry-run=client -o yaml | kubectl apply -f -
  echo "[helm-cluster-e2e] OK: Generated ephemeral CA + PKCS#8 Gateway TLS Secret (${TLS_SECRET})"
}

smoke_cluster() {
  local mode="$1"
  cleanup_pf
  kubectl -n "${NS}" port-forward "svc/${RELEASE}-tiering-kv-gateway" 16389:6379 >"${TLS_DIR}/pf-helm-cluster-gw.log" 2>&1 &
  PF_PIDS+=("$!")
  sleep 3

  CLUSTER_PWD="${CLUSTER_PWD}" python3 - "${TLS_DIR}/ca.crt" "${mode}" <<'PY'
import os
import socket
import ssl
import sys
import time

password = os.environ["CLUSTER_PWD"]
ca_file = sys.argv[1]
mode = sys.argv[2]

def send_cmd(sock, *parts):
    buf = f"*{len(parts)}\r\n".encode()
    for p in parts:
        b = p.encode()
        buf += f"${len(b)}\r\n".encode() + b + b"\r\n"
    sock.sendall(buf)

def read_line(f):
    line = f.readline()
    if not line:
        raise EOFError("unexpected EOF reading RESP line")
    return line.rstrip(b"\r\n").decode("utf-8", errors="replace")

def read_resp(f):
    line = read_line(f)
    prefix = line[0]
    body = line[1:]
    if prefix in ("+", "-", ":"):
        return prefix + body
    if prefix == "$":
        length = int(body)
        if length < 0:
            return None
        data = f.read(length)
        f.read(2)  # CRLF
        return data.decode("utf-8", errors="replace")
    raise AssertionError(f"Unexpected RESP prefix: {line!r}")

def cmd(sock, f, *parts):
    send_cmd(sock, *parts)
    return read_resp(f)

# 1. Plaintext TCP against TLS-enabled Gateway MUST fail
plain_ok = False
try:
    with socket.create_connection(("127.0.0.1", 16389), timeout=3) as plain:
        plain.settimeout(3)
        send_cmd(plain, "PING")
        data = plain.recv(128)
        if b"+PONG" in data:
            plain_ok = True
except OSError:
    plain_ok = False
assert not plain_ok, "Plaintext TCP unexpectedly succeeded against TLS-enabled Gateway"

# 2. Real TLS handshake (CA + localhost SAN) + AUTH barrier + cross-Region distributed ops
ctx = ssl.create_default_context(cafile=ca_file)
last_err = None
for attempt in range(1, 16):
    try:
        with socket.create_connection(("127.0.0.1", 16389), timeout=5) as raw:
            with ctx.wrap_socket(raw, server_hostname="localhost") as s:
                s.settimeout(10)
                f = s.makefile("rb")
                unauth = cmd(s, f, "PING")
                assert unauth.startswith("-NOAUTH"), f"Expected -NOAUTH, got {unauth!r}"
                wrong = cmd(s, f, "AUTH", "bad-secret")
                assert wrong.startswith("-WRONGPASS"), f"Expected -WRONGPASS, got {wrong!r}"
                assert cmd(s, f, "AUTH", password) == "+OK"
                assert cmd(s, f, "PING") == "+PONG"

                if mode == "init":
                    for i in range(20):
                        reply = cmd(s, f, "SET", f"cluster:k{i}", f"val-{i}")
                        assert reply == "+OK", f"SET cluster:k{i} failed: {reply!r}"

                for i in range(20):
                    got = cmd(s, f, "GET", f"cluster:k{i}")
                    assert got == f"val-{i}", f"GET cluster:k{i} expected val-{i}, got {got!r}"

                dbsize = cmd(s, f, "DBSIZE")
                assert dbsize == ":20", f"Expected DBSIZE :20, got {dbsize!r}"

                if mode == "init":
                    bgsave = cmd(s, f, "BGSAVE")
                    assert bgsave.startswith("+"), f"Unexpected BGSAVE reply: {bgsave!r}"

                info_cluster = cmd(s, f, "INFO", "cluster")
                assert "cluster_enabled:1" in info_cluster, f"Missing cluster_enabled:1 in {info_cluster!r}"
                assert "cluster_mode:distributed" in info_cluster, f"Missing cluster_mode:distributed in {info_cluster!r}"
                assert "cluster_regions:2" in info_cluster, f"Missing cluster_regions:2 in {info_cluster!r}"
                print(f"[helm-cluster-e2e] OK ({mode}): TLS+AUTH + 20 cross-region keys + DBSIZE=20 + INFO cluster")
                sys.exit(0)
    except Exception as exc:
        last_err = exc
        print(f"[helm-cluster-e2e] attempt {attempt}/15 transient error: {exc}", file=sys.stderr)
        time.sleep(2)

raise SystemExit(f"[helm-cluster-e2e] FAILED after retries: {last_err}")
PY
  cleanup_pf
}

case "${1:-run}" in
  run)
    echo "[helm-cluster-e2e] 1/5 Preparing namespace ${NS} & ephemeral Gateway TLS Secret"
    kubectl create namespace "${NS}" --dry-run=client -o yaml | kubectl apply -f -
    generate_tls_secret

    echo "[helm-cluster-e2e] 2/5 Installing Helm chart (${RELEASE}) in distributed mode=cluster (3 meta / 2 storage / 1 gateway)"
    SECRETS_VALUES="${TLS_DIR}/helm-cluster-secrets.yaml"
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
      --set "tieringKv.cluster.metadataReplicas=3" \
      --set "tieringKv.cluster.storageReplicas=2" \
      --set "tieringKv.cluster.gatewayReplicas=1" \
      --set "tieringKv.cluster.pdbMinAvailable=1" \
      --set "tieringKv.persistence.enabled=false" \
      --set "tieringKv.javaOpts=-XX:+UseSerialGC -Xms64m -Xmx160m" \
      --set "tieringKv.resources.requests.cpu=50m" \
      --set "tieringKv.resources.requests.memory=128Mi" \
      --set "tieringKv.resources.limits.cpu=500m" \
      --set "tieringKv.resources.limits.memory=320Mi" \
      --set "tieringKv.tls.enabled=true" \
      --set "tieringKv.tls.existingSecret=${TLS_SECRET}" \
      --set "tieringKv.auth.enabled=true" \
      --set "consoleServer.enabled=false" \
      --set "consoleWeb.enabled=false"

    # Assert replica counts & both cluster PDBs
    meta_ready="$(kubectl -n "${NS}" get sts "${RELEASE}-tiering-kv-meta" -o jsonpath='{.status.readyReplicas}')"
    storage_ready="$(kubectl -n "${NS}" get sts "${RELEASE}-tiering-kv-storage" -o jsonpath='{.status.readyReplicas}')"
    gw_ready="$(kubectl -n "${NS}" get deploy "${RELEASE}-tiering-kv-gateway" -o jsonpath='{.status.readyReplicas}')"
    test "${meta_ready}" = "3"
    test "${storage_ready}" = "2"
    test "${gw_ready}" = "1"
    meta_pdb="$(kubectl -n "${NS}" get pdb "${RELEASE}-tiering-kv-meta" -o jsonpath='{.spec.minAvailable}')"
    storage_pdb="$(kubectl -n "${NS}" get pdb "${RELEASE}-tiering-kv-storage" -o jsonpath='{.spec.minAvailable}')"
    test "${meta_pdb}" = "1"
    test "${storage_pdb}" = "1"
    echo "[helm-cluster-e2e] OK: Workloads ready (meta=3/3, storage=2/2, gateway=1/1) & PDBs active (minAvailable=1)"

    echo "[helm-cluster-e2e] 3/5 Running TLS+AUTH distributed RESP cross-region smoke"
    smoke_cluster "init"

    echo "[helm-cluster-e2e] 4/5 Scaling Gateway online 1 -> 2 via helm upgrade --wait"
    helm upgrade "${RELEASE}" deploy/helm/tiering-kv \
      -n "${NS}" \
      --reuse-values \
      --wait --timeout 5m \
      --set "tieringKv.cluster.gatewayReplicas=2"

    gw_ready_after="$(kubectl -n "${NS}" get deploy "${RELEASE}-tiering-kv-gateway" -o jsonpath='{.status.readyReplicas}')"
    test "${gw_ready_after}" = "2"
    echo "[helm-cluster-e2e] OK: Gateway scaled online to 2/2 ready"
    smoke_cluster "verify"

    echo "[helm-cluster-e2e] 5/5 Uninstalling distributed Helm release cleanly"
    helm uninstall "${RELEASE}" -n "${NS}" --wait
    kubectl -n "${NS}" wait --for=delete pod -l "app.kubernetes.io/instance=${RELEASE}" --timeout=60s || true
    remaining="$(kubectl -n "${NS}" get pods -l "app.kubernetes.io/instance=${RELEASE}" --no-headers | wc -l | tr -d ' ')"
    test "${remaining}" = "0"
    echo "[helm-cluster-e2e] ALL 5 STAGES PASSED!"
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
