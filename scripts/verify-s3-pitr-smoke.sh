#!/usr/bin/env bash
set -euo pipefail

# Wave 4 K3-3 Real RustFS S3 PITR End-to-End Smoke Verification (ADR-0378):
# Verifies hand-written pure-JDK 21 SigV4 S3ArchiveStore + SnapshotArchiver + WalArchiver +
# SNAPSHOT.VERIFY / PITR.WINDOW / PITR.PLAN + offline PitrRestoreCli against the live
# rustfs/rustfs container in docker-compose-s3-e2e:
#   1. Boot ephemeral tiering-kv configured with wal.archive.backend=s3 -> real RustFS (tk-minio);
#   2. Write baseline data -> BGSAVE -> verify snapshot archived in RustFS (SNAPSHOT.VERIFY);
#   3. Write T1 data -> capture T1 -> FLUSHALL -> write LATEST data -> wait for WAL archive in RustFS;
#   4. Destroy source container & delete ALL local wal/cold/snapshots directories;
#   5. Run offline PitrRestoreCli purely against RustFS (--dry-run, T1 restore, LATEST restore);
#   6. Boot two fresh tiering-kv containers on the restored isolated dirs & assert exact RESP GET results.

S3_CONTAINER="${S3_CONTAINER:-tk-minio}"
CORE_CONTAINER="${CORE_CONTAINER:-tk-core}"
S3_ACCESS_KEY="${CONSOLE_BACKUP_S3_ACCESS_KEY:-minioadmin}"
S3_SECRET_KEY="${CONSOLE_BACKUP_S3_SECRET_KEY:-minioadmin}"
S3_BUCKET="tiering-pitr-smoke"
S3_PREFIX="e2e-pitr/"

SRC_CONTAINER="tk-pitr-smoke-src"
T1_CONTAINER="tk-pitr-smoke-t1"
LATEST_CONTAINER="tk-pitr-smoke-latest"

NETWORK_NAME="$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{"\n"}}{{end}}' "${S3_CONTAINER}" | head -n 1)"
CORE_IMAGE="$(docker inspect -f '{{.Config.Image}}' "${CORE_CONTAINER}")"

if [[ -z "${NETWORK_NAME}" || -z "${CORE_IMAGE}" ]]; then
  echo "ERROR: failed discovering compose network (${NETWORK_NAME}) or core image (${CORE_IMAGE})" >&2
  exit 1
fi

WORK_DIR="$(mktemp -d)"
chmod 700 "${WORK_DIR}"
mkdir -p "${WORK_DIR}/src-data" "${WORK_DIR}/restore" "${WORK_DIR}/cfg"
# v7.3.3 M5-P2-09：生成随机临时口令并通过 0600 env-file 传入容器，严禁 -e 凭据暴露于 argv 及 0.0.0.0 无认证暴露
SMOKE_AUTH_PWD="pitr-smoke-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
S3_ENV_FILE="${WORK_DIR}/s3-secrets.env"
umask 077
cat > "${S3_ENV_FILE}" <<ENVEOF
TIERING_ARCHIVE_S3_ACCESS_KEY=${S3_ACCESS_KEY}
TIERING_ARCHIVE_S3_SECRET_KEY=${S3_SECRET_KEY}
TIERING_PASSWORD=${SMOKE_AUTH_PWD}
ENVEOF
chmod 600 "${S3_ENV_FILE}"
umask 022

cleanup() {
  local rc=$?
  if [[ "${rc}" -ne 0 ]]; then
    echo "=== Diagnostics on failure (exit=${rc}) ===" >&2
    for cname in "${SRC_CONTAINER}" "${T1_CONTAINER}" "${LATEST_CONTAINER}"; do
      if docker ps -a --format '{{.Names}}' | grep -qx "${cname}"; then
        echo "--- docker logs ${cname} (last 120 lines) ---" >&2
        docker logs --tail=120 "${cname}" >&2 || true
      fi
    done
    echo "--- docker logs ${S3_CONTAINER} (last 60 lines) ---" >&2
    docker logs --tail=60 "${S3_CONTAINER}" >&2 || true
  fi
  docker rm -f "${SRC_CONTAINER}" "${T1_CONTAINER}" "${LATEST_CONTAINER}" >/dev/null 2>&1 || true
  rm -rf "${WORK_DIR}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

cat > "${WORK_DIR}/cfg/src.yaml" <<YAML
server:
  host: 0.0.0.0
  port: 6379
storage:
  data-dir: /work/src-data
wal:
  fsync-policy: EVERY_SEC
  max-segment-bytes: 4194304
  shards: 2
  io-mode: nio
  preallocate: true
  archive:
    enabled: true
    backend: s3
    archive-snapshots: true
    poll-interval-ms: 500
    timeout-seconds: 2
    s3:
      endpoint: http://minio:9000
      region: us-east-1
      bucket: ${S3_BUCKET}
      prefix: ${S3_PREFIX}
      path-style: true
      auto-create-bucket: true
observability:
  management-port: 9100
YAML

cat > "${WORK_DIR}/cfg/restore-t1.yaml" <<'YAML'
server:
  host: 0.0.0.0
  port: 6379
storage:
  data-dir: /work/restore/t1
wal:
  shards: 2
  io-mode: nio
  preallocate: false
observability:
  management-port: 9100
YAML

cat > "${WORK_DIR}/cfg/restore-latest.yaml" <<'YAML'
server:
  host: 0.0.0.0
  port: 6379
storage:
  data-dir: /work/restore/latest
wal:
  shards: 2
  io-mode: nio
  preallocate: false
observability:
  management-port: 9100
YAML
chmod -R a+rX "${WORK_DIR}/cfg"

HOST_UID_GID="$(id -u):$(id -g)"

echo "=== [1/6] Starting ephemeral S3-archiving tiering-kv (${CORE_IMAGE}) on network ${NETWORK_NAME} ==="
docker run -d --name "${SRC_CONTAINER}" \
  -u "${HOST_UID_GID}" \
  -w /tmp \
  --network "${NETWORK_NAME}" \
  -p 127.0.0.1:16379:6379 \
  --env-file "${S3_ENV_FILE}" \
  -v "${WORK_DIR}:/work" \
  --entrypoint java \
  "${CORE_IMAGE}" \
  -Duser.home=/tmp -Xmx512m -cp /app/tiering-kv.jar io.tieringkv.Main --config /work/cfg/src.yaml >/dev/null

wait_resp_ready() {
  local port="$1"
  local cname="$2"
  for _ in $(seq 1 40); do
    if SMOKE_AUTH_PWD="${SMOKE_AUTH_PWD}" python3 - "$port" <<'PY' >/dev/null 2>&1
import os, socket, sys
pwd = os.environ["SMOKE_AUTH_PWD"].encode("utf-8")
s = socket.create_connection(("127.0.0.1", int(sys.argv[1])), timeout=2)
try:
    f = s.makefile("rb")
    s.sendall(b"*2\r\n$4\r\nAUTH\r\n$" + str(len(pwd)).encode() + b"\r\n" + pwd + b"\r\n")
    assert f.readline().startswith(b"+OK")
    s.sendall(b"*1\r\n$4\r\nPING\r\n")
    assert f.readline().startswith(b"+PONG")
finally:
    s.close()
PY
    then
      return 0
    fi
    sleep 1
  done
  echo "ERROR: container ${cname} failed to answer PING on 127.0.0.1:${port}" >&2
  docker logs --tail=120 "${cname}" >&2 || true
  exit 1
}

wait_resp_ready 16379 "${SRC_CONTAINER}"

echo "=== [2/6] Running BGSAVE + SnapshotArchiver + WalArchiver + SNAPSHOT.VERIFY / PITR.WINDOW / PITR.PLAN against real RustFS ==="
T1_MS="$(SMOKE_AUTH_PWD="${SMOKE_AUTH_PWD}" python3 - <<'PY'
import json, os, socket, sys, time

def resp_cmd(sock, *args):
    buf = f"*{len(args)}\r\n".encode()
    for a in args:
        b = str(a).encode("utf-8")
        buf += f"${len(b)}\r\n".encode() + b + b"\r\n"
    sock.sendall(buf)
    return read_reply(sock)

def read_line(f):
    line = f.readline()
    if not line:
        raise RuntimeError("EOF from RESP server")
    return line[:-2]

def read_reply(sock):
    f = sock.makefile("rb")
    prefix = f.read(1)
    if prefix == b"+":
        return read_line(f).decode("utf-8")
    if prefix == b"-":
        raise RuntimeError("RESP ERR: " + read_line(f).decode("utf-8"))
    if prefix == b":":
        return int(read_line(f))
    if prefix == b"$":
        n = int(read_line(f))
        if n == -1:
            return None
        data = f.read(n)
        f.read(2)
        return data.decode("utf-8")
    raise RuntimeError(f"Unsupported RESP prefix: {prefix!r}")

def parse_info(text):
    out = {}
    for line in text.splitlines():
        if ":" in line and not line.startswith("#"):
            k, v = line.split(":", 1)
            out[k.strip()] = v.strip()
    return out

s = socket.create_connection(("127.0.0.1", 16379), timeout=10)
try:
    assert resp_cmd(s, "AUTH", os.environ["SMOKE_AUTH_PWD"]) == "OK"
    # Write baseline keys across both WAL shards
    for i in range(6):
        assert resp_cmd(s, "SET", f"pitr:base:{i}", f"base-val-{i}") == "OK"

    # Trigger BGSAVE and wait for local commit + RustFS snapshot archive
    bgsave = resp_cmd(s, "BGSAVE")
    print(f"BGSAVE -> {bgsave}", file=sys.stderr)
    snap_id = None
    for _ in range(30):
        info = parse_info(resp_cmd(s, "INFO", "persistence"))
        if info.get("rdb_bgsave_in_progress") == "0" and info.get("consistent_snapshot_id") and int(info.get("snapshot_archive_total", "0")) >= 1:
            assert info.get("wal_archive_backend") == "s3", info
            assert int(info.get("snapshot_archive_failed_total", "0")) == 0, info
            snap_id = info["consistent_snapshot_id"]
            break
        time.sleep(0.5)
    assert snap_id, "Timed out waiting for BGSAVE + RustFS SnapshotArchiver"
    print(f"Snapshot archived to real RustFS: {snap_id}", file=sys.stderr)

    # SNAPSHOT.VERIFY must report valid=true and archivedInStore=true
    verify = json.loads(resp_cmd(s, "SNAPSHOT.VERIFY"))
    print(f"SNAPSHOT.VERIFY -> {verify}", file=sys.stderr)
    assert verify["valid"] is True and verify["archivedInStore"] is True, verify

    # Write T1 post-snapshot keys across both shards
    time.sleep(0.2)
    for i in range(4):
        assert resp_cmd(s, "SET", f"pitr:t1:{i}", f"t1-val-{i}") == "OK"
    time.sleep(0.3)
    t1_ms = int(time.time() * 1000)
    time.sleep(0.3)

    # Execute FLUSHALL and write post-clear LATEST keys
    assert resp_cmd(s, "FLUSHALL") == "OK"
    for i in range(4):
        assert resp_cmd(s, "SET", f"pitr:latest:{i}", f"latest-val-{i}") == "OK"

    # Write post-LATEST sentinel keys across both WAL shards with timestamp >= t_sentinel
    # so once WalArchiver seals & uploads them we know all pitr:latest:* writes are safely in RustFS.
    time.sleep(0.05)
    t_sentinel = int(time.time() * 1000)
    for i in range(8):
        assert resp_cmd(s, "SET", f"pitr:sentinel:{i}", f"done-{i}") == "OK"

    # Wait for WalArchiver (timeout-seconds=2, poll=500ms) to seal & archive all WAL shards to RustFS
    ready = False
    last_diag = {}
    for _ in range(60):
        info = parse_info(resp_cmd(s, "INFO", "persistence"))
        win = json.loads(resp_cmd(s, "PITR.WINDOW"))
        plan_t1 = json.loads(resp_cmd(s, "PITR.PLAN", str(t1_ms)))
        plan_latest = json.loads(resp_cmd(s, "PITR.PLAN", "LATEST"))
        last_diag = {
            "info_archive": {k: v for k, v in info.items() if "archive" in k or "snapshot" in k},
            "win": win,
            "plan_t1": plan_t1,
            "plan_latest": plan_latest,
            "t1_ms": t1_ms,
            "t_sentinel": t_sentinel,
        }
        if (
            win.get("archiveBackend") == "s3"
            and win.get("latestTimestampMillis", 0) >= t_sentinel
            and plan_t1.get("valid") is True
            and plan_latest.get("valid") is True
            and plan_latest.get("clearBarriersCrossed", 0) >= 1
        ):
            # Allow one extra archiveTimeout cycle so both shards finish sealing any staggered tail writes
            time.sleep(2.6)
            win = json.loads(resp_cmd(s, "PITR.WINDOW"))
            plan_t1 = json.loads(resp_cmd(s, "PITR.PLAN", str(t1_ms)))
            plan_latest = json.loads(resp_cmd(s, "PITR.PLAN", "LATEST"))
            print(f"PITR.WINDOW -> backend={win['archiveBackend']} snaps={len(win['snapshots'])} latestTs={win['latestTimestampMillis']}", file=sys.stderr)
            print(f"PITR.PLAN(T1) -> valid={plan_t1['valid']} segs={plan_t1['segmentsToReplay']} barriers={plan_t1['clearBarriersCrossed']}", file=sys.stderr)
            print(f"PITR.PLAN(LATEST) -> valid={plan_latest['valid']} segs={plan_latest['segmentsToReplay']} barriers={plan_latest['clearBarriersCrossed']}", file=sys.stderr)
            assert plan_t1.get("valid") is True and plan_t1.get("clearBarriersCrossed") == 0, plan_t1
            assert plan_latest.get("valid") is True and plan_latest.get("clearBarriersCrossed", 0) >= 1, plan_latest
            ready = True
            break
        time.sleep(0.5)
    if not ready:
        print("TIMEOUT DIAGNOSTICS: " + json.dumps(last_diag), file=sys.stderr)
    assert ready, "Timed out waiting for RustFS WAL archive & PITR.PLAN readiness"
    print(t1_ms)
finally:
    s.close()
PY
)"

echo "=== [3/6] Destroying source container and wiping ALL local data/snapshots (only real RustFS remains) ==="
docker rm -f "${SRC_CONTAINER}" >/dev/null
rm -rf "${WORK_DIR}/src-data"
test ! -e "${WORK_DIR}/src-data"

echo "=== [4/6] Running offline PitrRestoreCli purely against real RustFS (--dry-run, T1=${T1_MS}, LATEST) ==="
run_pitr_cli() {
  docker run --rm \
    -u "${HOST_UID_GID}" \
    -w /tmp \
    --network "${NETWORK_NAME}" \
    --env-file "${S3_ENV_FILE}" \
    -v "${WORK_DIR}:/work" \
    --entrypoint java \
    "${CORE_IMAGE}" \
    -Duser.home=/tmp -DLOG_LEVEL=ERROR -Xmx512m -cp /app/tiering-kv.jar io.tieringkv.storage.pitr.PitrRestoreCli "$@"
}

dry_json="$(run_pitr_cli \
  --archive-type s3 \
  --s3-endpoint http://minio:9000 \
  --s3-bucket "${S3_BUCKET}" \
  --s3-prefix "${S3_PREFIX}" \
  --snapshot-id LATEST \
  --target-ts "${T1_MS}" \
  --dry-run)"
echo "CLI --dry-run -> ${dry_json}"
python3 -c 'import json,sys; s=sys.argv[1]; p,_=json.JSONDecoder().raw_decode(s[s.index("{"):]); assert p["valid"] is True and p["snapshotSource"]=="ARCHIVE", p' "${dry_json}"

t1_report="$(run_pitr_cli \
  --archive-type s3 \
  --s3-endpoint http://minio:9000 \
  --s3-bucket "${S3_BUCKET}" \
  --s3-prefix "${S3_PREFIX}" \
  --snapshot-id LATEST \
  --target-ts "${T1_MS}" \
  --target-dir /work/restore/t1)"
echo "CLI T1 restore report -> ${t1_report}"
test -f "${WORK_DIR}/restore/t1/pitr-recovery-report.json"
python3 -c 'import json,sys; r=json.load(open(sys.argv[1], encoding="utf-8")); assert r["clearBarriersCrossed"] == 0, r' "${WORK_DIR}/restore/t1/pitr-recovery-report.json"

latest_report="$(run_pitr_cli \
  --archive-type s3 \
  --s3-endpoint http://minio:9000 \
  --s3-bucket "${S3_BUCKET}" \
  --s3-prefix "${S3_PREFIX}" \
  --snapshot-id LATEST \
  --target-ts LATEST \
  --target-dir /work/restore/latest)"
echo "CLI LATEST restore report -> ${latest_report}"
test -f "${WORK_DIR}/restore/latest/pitr-recovery-report.json"
python3 -c 'import json,sys; r=json.load(open(sys.argv[1], encoding="utf-8")); assert r["clearBarriersCrossed"] == 1, r' "${WORK_DIR}/restore/latest/pitr-recovery-report.json"

echo "=== [5/6] Booting fresh tiering-kv containers on T1 and LATEST restored isolated dirs ==="
docker run -d --name "${T1_CONTAINER}" \
  -u "${HOST_UID_GID}" \
  -w /tmp \
  --network "${NETWORK_NAME}" \
  -p 127.0.0.1:16380:6379 \
  --env-file "${S3_ENV_FILE}" \
  -v "${WORK_DIR}:/work" \
  --entrypoint java \
  "${CORE_IMAGE}" \
  -Duser.home=/tmp -Xmx512m -cp /app/tiering-kv.jar io.tieringkv.Main --config /work/cfg/restore-t1.yaml >/dev/null

docker run -d --name "${LATEST_CONTAINER}" \
  -u "${HOST_UID_GID}" \
  -w /tmp \
  --network "${NETWORK_NAME}" \
  -p 127.0.0.1:16381:6379 \
  --env-file "${S3_ENV_FILE}" \
  -v "${WORK_DIR}:/work" \
  --entrypoint java \
  "${CORE_IMAGE}" \
  -Duser.home=/tmp -Xmx512m -cp /app/tiering-kv.jar io.tieringkv.Main --config /work/cfg/restore-latest.yaml >/dev/null

wait_resp_ready 16380 "${T1_CONTAINER}"
wait_resp_ready 16381 "${LATEST_CONTAINER}"

echo "=== [6/6] Verifying live RESP data on both RustFS-restored instances ==="
SMOKE_AUTH_PWD="${SMOKE_AUTH_PWD}" python3 - <<'PY'
import os, socket

def get_key(port, key):
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    try:
        pwd = os.environ["SMOKE_AUTH_PWD"].encode("utf-8")
        s.sendall(b"*2\r\n$4\r\nAUTH\r\n$" + str(len(pwd)).encode() + b"\r\n" + pwd + b"\r\n")
        f = s.makefile("rb")
        assert f.readline().startswith(b"+OK")
        kb = key.encode("utf-8")
        s.sendall(b"*2\r\n$3\r\nGET\r\n$" + str(len(kb)).encode() + b"\r\n" + kb + b"\r\n")
        prefix = f.read(1)
        assert prefix == b"$", f"unexpected prefix {prefix!r}"
        n = int(f.readline()[:-2])
        if n == -1:
            return None
        val = f.read(n).decode("utf-8")
        return val
    finally:
        s.close()

# T1 instance (before FLUSHALL): base + t1 keys present, latest & sentinel keys absent
for i in range(6):
    assert get_key(16380, f"pitr:base:{i}") == f"base-val-{i}", f"T1 base:{i} mismatch"
for i in range(4):
    assert get_key(16380, f"pitr:t1:{i}") == f"t1-val-{i}", f"T1 t1:{i} mismatch"
    assert get_key(16380, f"pitr:latest:{i}") is None, f"T1 latest:{i} must be nil"
for i in range(8):
    assert get_key(16380, f"pitr:sentinel:{i}") is None, f"T1 sentinel:{i} must be nil"

# LATEST instance (after FLUSHALL): base + t1 keys gone, latest & sentinel keys present
for i in range(6):
    assert get_key(16381, f"pitr:base:{i}") is None, f"LATEST base:{i} must be nil"
for i in range(4):
    assert get_key(16381, f"pitr:t1:{i}") is None, f"LATEST t1:{i} must be nil"
    assert get_key(16381, f"pitr:latest:{i}") == f"latest-val-{i}", f"LATEST latest:{i} mismatch"
for i in range(8):
    assert get_key(16381, f"pitr:sentinel:{i}") == f"done-{i}", f"LATEST sentinel:{i} mismatch"

print("Real RustFS S3 PITR E2E Smoke PASSED (T1 & LATEST 100% verified!)")
PY
