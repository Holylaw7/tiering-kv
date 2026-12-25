#!/usr/bin/env bash
set -euo pipefail

# Tiering-KV Dual-Cloud Automated Verification & Benchmark Gate
#
# Runs isolated verification (--quick) or milestone benchmark comparisons (--bench)
# across two remote Linux hosts logical roles (ESSD and HDD) configured via
# .env.cloud-test.local (gitignored) or exported TIERING_CLOUD_* variables.
#
# OSS / GitHub CI behavior: if the env file is missing and required env vars are
# not all exported, exits 0 cleanly with a skip notice.
#
# Client dependency: pure Python 3 stdlib on remote hosts (no redis-py required).
# Never hardcodes or prints host addresses, SSH aliases, keys, or credentials.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

MODE="quick"
STAGE="strict"
JAR_ARG=""
ENV_FILE="${TIERING_CLOUD_ENV_FILE:-$REPO_ROOT/.env.cloud-test.local}"
DRY_RUN=0

usage() {
    cat <<'EOF'
Usage: scripts/cloud-gate.sh [options]

Modes:
  --quick                         Run dual-cloud verification gate (default, ~2-5 min)
  --bench                         Run milestone benchmark suite vs v7.2.1 baselines (~10 min)

Options:
  --stage <name>                  Stage gating for --quick: baseline|batch1|batch2|stage3|strict
                                  (default: strict)
  --jar <path>                    Explicit path to shaded tiering-server JAR
  --env-file <path>               Path to local cloud env file
                                  (default: $TIERING_CLOUD_ENV_FILE or .env.cloud-test.local)
  --dry-run                       Print resolved plan without connecting via SSH
  -h, --help                      Show this help

Required env vars (via env file or exported):
  TIERING_CLOUD_ESSD_HOST         SSH target for ESSD role host
  TIERING_CLOUD_HDD_HOST          SSH target for HDD role host
  TIERING_CLOUD_REMOTE_DIR        Remote writable base directory for isolated run dirs

Optional env vars:
  TIERING_CLOUD_JAR               Shaded server JAR override
  TIERING_CLOUD_ENV_FILE          Default env file path override
EOF
}

while (($#)); do
    case "$1" in
        --quick) MODE="quick"; shift ;;
        --bench) MODE="bench"; shift ;;
        --stage)
            STAGE="${2:?missing value for --stage}"
            shift 2
            ;;
        --stage=*)
            STAGE="${1#*=}"
            shift
            ;;
        --jar)
            JAR_ARG="${2:?missing value for --jar}"
            shift 2
            ;;
        --jar=*)
            JAR_ARG="${1#*=}"
            shift
            ;;
        --env-file)
            ENV_FILE="${2:?missing value for --env-file}"
            shift 2
            ;;
        --env-file=*)
            ENV_FILE="${1#*=}"
            shift
            ;;
        --dry-run) DRY_RUN=1; shift ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "cloud-gate: unknown option '$1' (try --help)" >&2
            exit 2
            ;;
    esac
done

case "$STAGE" in
    baseline|batch1|batch2|stage3|strict) ;;
    *)
        echo "cloud-gate: invalid --stage '$STAGE' (expected baseline|batch1|batch2|stage3|strict)" >&2
        exit 2
        ;;
esac

# Safe CRLF-immune env loader (does not overwrite already-exported vars)
load_env_file() {
    local file="$1"
    local line key val first_char last_char
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        [[ -z "$line" || "$line" =~ ^[[:space:]]*# ]] && continue
        line="${line#"${line%%[![:space:]]*}"}"
        if [[ "$line" =~ ^export[[:space:]]+ ]]; then
            line="${line#export}"
            line="${line#"${line%%[![:space:]]*}"}"
        fi
        if [[ "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
            key="${BASH_REMATCH[1]}"
            val="${BASH_REMATCH[2]}"
            if [[ -z "${!key+x}" ]]; then
                if (( ${#val} >= 2 )); then
                    first_char="${val:0:1}"
                    last_char="${val: -1}"
                    if [[ ( "$first_char" == '"' && "$last_char" == '"' ) || ( "$first_char" == "'" && "$last_char" == "'" ) ]]; then
                        val="${val:1:${#val}-2}"
                    fi
                fi
                export "$key=$val"
            fi
        fi
    done < "$file"
}

ENV_FILE_FOUND=0
if [[ -f "$ENV_FILE" ]]; then
    ENV_FILE_FOUND=1
    load_env_file "$ENV_FILE"
fi

ESSD_HOST="${TIERING_CLOUD_ESSD_HOST:-}"
HDD_HOST="${TIERING_CLOUD_HDD_HOST:-}"
REMOTE_BASE_DIR="${TIERING_CLOUD_REMOTE_DIR:-}"

HAVE_ALL_ENV=0
if [[ -n "$ESSD_HOST" && -n "$HDD_HOST" && -n "$REMOTE_BASE_DIR" ]]; then
    HAVE_ALL_ENV=1
fi

# Parse exact pom.xml <revision>
REVISION="$(sed -n 's:.*<revision>\([^<]*\)</revision>.*:\1:p' "$REPO_ROOT/pom.xml" | head -n 1 | tr -d '\r[:space:]')"
if [[ -z "$REVISION" ]]; then
    echo "cloud-gate: ERROR cannot parse <revision> from pom.xml" >&2
    exit 2
fi

BUILD_HINT="mvn -B -pl tiering-server -am -DskipTests -Dspotbugs.skip=true package"

resolve_jar() {
    if [[ -n "$JAR_ARG" ]]; then
        if [[ -f "$JAR_ARG" ]]; then
            JAR_PATH="$JAR_ARG"
            JAR_SOURCE="--jar"
            return 0
        fi
        return 1
    fi
    if [[ -n "${TIERING_CLOUD_JAR:-}" ]]; then
        if [[ -f "$TIERING_CLOUD_JAR" ]]; then
            JAR_PATH="$TIERING_CLOUD_JAR"
            JAR_SOURCE="TIERING_CLOUD_JAR"
            return 0
        fi
        return 1
    fi
    # v7.3.3 M5-P2-07：移除世界可写 /var/tmp 候选目录，仅信任仓库自身构建产物
    local candidates=(
        "$REPO_ROOT/tiering-server/target/tiering-server-${REVISION}-shaded.jar"
        "$REPO_ROOT/tiering-cluster/target/tiering-cluster-${REVISION}-shaded.jar"
    )
    local c
    for c in "${candidates[@]}"; do
        if [[ -f "$c" ]]; then
            JAR_PATH="$c"
            JAR_SOURCE="auto"
            return 0
        fi
    done
    return 1
}

JAR_PATH=""
JAR_SOURCE="missing"
JAR_FOUND=0
if resolve_jar; then
    JAR_FOUND=1
fi

if (( DRY_RUN )); then
    essd_state="missing"; [[ -n "$ESSD_HOST" ]] && essd_state="configured"
    hdd_state="missing"; [[ -n "$HDD_HOST" ]] && hdd_state="configured"
    dir_state="missing"; [[ -n "$REMOTE_BASE_DIR" ]] && dir_state="configured"
    env_state="missing"; (( ENV_FILE_FOUND )) && env_state="found"
    jar_state="missing (build: $BUILD_HINT)"
    if (( JAR_FOUND )); then
        jar_state="$JAR_PATH ($JAR_SOURCE)"
    fi
    cat <<EOF
cloud-gate dry-run plan:
  mode:        ${MODE}
  stage:       ${STAGE}
  revision:    ${REVISION}
  env_file:    ${env_state}
  roles:       ESSD=${essd_state}, HDD=${hdd_state}, remote_dir=${dir_state}
  jar:         ${jar_state}
  ports:       ESSD=17379-17384/19700-19705, HDD=17479-17481/19800-19802
EOF
    if [[ "$MODE" == "quick" ]]; then
        cat <<'EOF'
  checks:
    - essd_health_basic          [always]
    - essd_client_compat         [batch2]
    - essd_security_poc          [batch2]
    - essd_slow_consumer_guard   [batch2]
    - essd_cold_redteam_21       [always]
    - essd_tmpfs_enospc          [batch2]
    - essd_1c1g_short_limit      [stage3]
    - hdd_fsync_always_gc        [always]
    - hdd_crash_kill9_recovery   [always]
EOF
    else
        cat <<'EOF'
  benchmarks (vs v7.2.1 baseline):
    - essd_rb_p1_get             (59880 ops/s)
    - essd_rb_p1_set             (26762 ops/s)
    - essd_rb_p16_get            (686466 ops/s)
    - essd_rb_p16_set            (175329 ops/s)
    - essd_1c1g_cold_stress      (3326 ops/s, RSS 559 MiB, P99 36.3 ms)
    - essd_2c2g_90_10_scan       (4007 ops/s, P99 10.02 ms, RSS 592 MiB)
    - hdd_fsync_always_c50       (4335 ops/s)
EOF
    fi
    exit 0
fi

# Graceful skip for OSS / GitHub CI when credentials are absent
if (( ! ENV_FILE_FOUND && ! HAVE_ALL_ENV )); then
    echo "cloud-gate: .env.cloud-test.local not found; skipping dual-cloud gate cleanly (exit 0)."
    exit 0
fi

if (( ! HAVE_ALL_ENV )); then
    echo "cloud-gate: ERROR missing required TIERING_CLOUD_ESSD_HOST, TIERING_CLOUD_HDD_HOST, or TIERING_CLOUD_REMOTE_DIR." >&2
    exit 2
fi

# v7.3.3 M5-P2-07：严格白名单校验远端目录，禁止相对路径、.. 穿越、引号、空白或 shell 元字符
if [[ ! "$REMOTE_BASE_DIR" =~ ^/[A-Za-z0-9._/-]+$ ]] || [[ "$REMOTE_BASE_DIR" == "/" ]] || [[ "$REMOTE_BASE_DIR" == *".."* ]]; then
    echo "cloud-gate: ERROR invalid TIERING_CLOUD_REMOTE_DIR (must match ^/[A-Za-z0-9._/-]+$ without '..')." >&2
    exit 2
fi

if (( ! JAR_FOUND )); then
    echo "cloud-gate: ERROR server shaded JAR not found for revision ${REVISION}." >&2
    if [[ -n "$JAR_ARG" ]]; then
        echo "  specified --jar path does not exist: ${JAR_ARG}" >&2
    elif [[ -n "${TIERING_CLOUD_JAR:-}" ]]; then
        echo "  specified TIERING_CLOUD_JAR path does not exist." >&2
    fi
    echo "  Build with: ${BUILD_HINT}" >&2
    exit 2
fi

SSH_OPTS=(-o BatchMode=yes -o ConnectTimeout=8 -o ServerAliveInterval=15 -o ServerAliveCountMax=3 -o StrictHostKeyChecking=accept-new)

ESSD_SSH_BIN=""
ESSD_SCP_BIN=""
ESSD_USE_WSLPATH=0
HDD_SSH_BIN=""
HDD_SCP_BIN=""
HDD_USE_WSLPATH=0

detect_ssh_for_role() {
    local role="$1"
    local host="$2"
    if command -v ssh >/dev/null 2>&1 && command -v scp >/dev/null 2>&1; then
        if ssh "${SSH_OPTS[@]}" "$host" true >/dev/null 2>&1; then
            if [[ "$role" == "ESSD" ]]; then
                ESSD_SSH_BIN="ssh"
                ESSD_SCP_BIN="scp"
                ESSD_USE_WSLPATH=0
            else
                HDD_SSH_BIN="ssh"
                HDD_SCP_BIN="scp"
                HDD_USE_WSLPATH=0
            fi
            return 0
        fi
    fi
    if command -v ssh.exe >/dev/null 2>&1 && command -v scp.exe >/dev/null 2>&1; then
        if ssh.exe "${SSH_OPTS[@]}" "$host" true >/dev/null 2>&1; then
            if [[ "$role" == "ESSD" ]]; then
                ESSD_SSH_BIN="ssh.exe"
                ESSD_SCP_BIN="scp.exe"
                ESSD_USE_WSLPATH=1
            else
                HDD_SSH_BIN="ssh.exe"
                HDD_SCP_BIN="scp.exe"
                HDD_USE_WSLPATH=1
            fi
            return 0
        fi
    fi
    echo "cloud-gate: ERROR unable to connect via SSH to role ${role}." >&2
    return 1
}

translate_scp_src() {
    local src="$1"
    local use_wslpath="$2"
    if (( use_wslpath )) && command -v wslpath >/dev/null 2>&1; then
        wslpath -w "$src"
    else
        printf '%s' "$src"
    fi
}

ssh_role() {
    local role="$1"
    shift
    if [[ "$role" == "ESSD" ]]; then
        "$ESSD_SSH_BIN" "${SSH_OPTS[@]}" "$ESSD_HOST" "$@"
    else
        "$HDD_SSH_BIN" "${SSH_OPTS[@]}" "$HDD_HOST" "$@"
    fi
}

scp_to_role() {
    local role="$1"
    local local_file="$2"
    local remote_dest="$3"
    local src
    if [[ "$role" == "ESSD" ]]; then
        src="$(translate_scp_src "$local_file" "$ESSD_USE_WSLPATH")"
        "$ESSD_SCP_BIN" -q "${SSH_OPTS[@]}" "$src" "${ESSD_HOST}:${remote_dest}"
    else
        src="$(translate_scp_src "$local_file" "$HDD_USE_WSLPATH")"
        "$HDD_SCP_BIN" -q "${SSH_OPTS[@]}" "$src" "${HDD_HOST}:${remote_dest}"
    fi
}

RUN_ID="$(date -u +%Y%m%d-%H%M%S)-$$"
REMOTE_RUN_DIR="${REMOTE_BASE_DIR%/}/gate-${RUN_ID}"
LOCAL_TMPDIR="$(mktemp -d "${TMPDIR:-/tmp}/tiering-cloud-gate.XXXXXX")"

ESSD_TOUCHED=0
HDD_TOUCHED=0
CLEANUP_DONE=0

cleanup_remote_role() {
    local role="$1"
    local ssh_bin host
    if [[ "$role" == "ESSD" ]]; then
        (( ESSD_TOUCHED )) || return 0
        ssh_bin="$ESSD_SSH_BIN"
        host="$ESSD_HOST"
    else
        (( HDD_TOUCHED )) || return 0
        ssh_bin="$HDD_SSH_BIN"
        host="$HDD_HOST"
    fi
    [[ -n "$ssh_bin" ]] || return 0
    local q_run_dir q_run_id
    printf -v q_run_dir '%q' "$REMOTE_RUN_DIR"
    printf -v q_run_id '%q' "$RUN_ID"
    "$ssh_bin" "${SSH_OPTS[@]}" "$host" "bash -s -- ${q_run_dir} ${q_run_id}" <<'CLEAN_EOF' >/dev/null 2>&1 || true
set +e
RUN_DIR="$1"
RID="$2"
MNT="$RUN_DIR/enospc-mnt"
# Kill any residual JVM or helper processes referencing this isolated run dir
for p in /proc/[0-9]*; do
    pid="${p##*/}"
    [[ "$pid" == "$$" || "$pid" == "$PPID" ]] && continue
    cmd="$(tr '\0' ' ' < "$p/cmdline" 2>/dev/null || true)"
    case "$cmd" in
        *"gate-${RID}"*)
            kill -TERM "$pid" 2>/dev/null || true
            ;;
    esac
done
sleep 0.4
for p in /proc/[0-9]*; do
    pid="${p##*/}"
    [[ "$pid" == "$$" || "$pid" == "$PPID" ]] && continue
    cmd="$(tr '\0' ' ' < "$p/cmdline" 2>/dev/null || true)"
    case "$cmd" in
        *"gate-${RID}"*)
            kill -KILL "$pid" 2>/dev/null || true
            ;;
    esac
done
if grep -qs " ${MNT} " /proc/mounts 2>/dev/null; then
    if [[ "$(id -u)" -eq 0 ]]; then
        umount -f "$MNT" 2>/dev/null || umount -l "$MNT" 2>/dev/null || true
    elif sudo -n true 2>/dev/null; then
        sudo -n umount -f "$MNT" 2>/dev/null || sudo -n umount -l "$MNT" 2>/dev/null || true
    fi
fi
rm -rf "$RUN_DIR" 2>/dev/null || true
CLEAN_EOF
}

cleanup() {
    local rc=$?
    if (( CLEANUP_DONE )); then
        return "$rc"
    fi
    CLEANUP_DONE=1
    set +e
    cleanup_remote_role "ESSD"
    cleanup_remote_role "HDD"
    if [[ -d "$LOCAL_TMPDIR" ]]; then
        rm -rf "$LOCAL_TMPDIR" 2>/dev/null || true
    fi
    return "$rc"
}
on_int() {
    cleanup
    exit 130
}
on_term() {
    cleanup
    exit 143
}
trap cleanup EXIT
trap on_int INT
trap on_term TERM

RUNNER_PY="$LOCAL_TMPDIR/gate_runner.py"
cat > "$RUNNER_PY" <<'PY_EOF'
#!/usr/bin/env python3
import glob
import json
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.request
import zlib


def encode_cmd(*parts):
    out = [f"*{len(parts)}\r\n".encode("ascii")]
    for p in parts:
        if isinstance(p, bytes):
            b = p
        elif isinstance(p, str):
            b = p.encode("utf-8")
        else:
            b = str(p).encode("ascii")
        out.append(f"${len(b)}\r\n".encode("ascii"))
        out.append(b)
        out.append(b"\r\n")
    return b"".join(out)


class RespError(Exception):
    pass


class RespClient:
    def __init__(self, host="127.0.0.1", port=17379, timeout=10.0):
        self.host = host
        self.port = port
        self.timeout = timeout
        self.sock = None
        self.buf = bytearray()
        self.pos = 0
        self.connect()

    def connect(self):
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.settimeout(self.timeout)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    def close(self, rst=False):
        if self.sock is None:
            return
        try:
            if rst:
                self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass
        self.sock = None

    def _fill(self, need=1):
        if self.pos > 65536 and self.pos >= len(self.buf) // 2:
            del self.buf[:self.pos]
            self.pos = 0
        while len(self.buf) - self.pos < need:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("EOF from server")
            self.buf.extend(chunk)

    def _readline(self):
        while True:
            idx = self.buf.find(b"\r\n", self.pos)
            if idx != -1:
                line = bytes(self.buf[self.pos:idx])
                self.pos = idx + 2
                return line
            self._fill(len(self.buf) - self.pos + 1)

    def _readbytes(self, n):
        self._fill(n + 2)
        data = bytes(self.buf[self.pos:self.pos + n])
        self.pos += n + 2
        return data

    def read_tagged(self):
        line = self._readline()
        if not line:
            raise RespError("empty RESP frame")
        tag = chr(line[0])
        rest = line[1:]
        if tag in ("+", "-"):
            return (tag, rest)
        if tag == ":":
            return (":", int(rest))
        if tag == "$":
            n = int(rest)
            if n < 0:
                return ("$", None)
            return ("$", self._readbytes(n))
        if tag == "*":
            n = int(rest)
            if n < 0:
                return ("*", None)
            return ("*", [self.read_tagged() for _ in range(n)])
        if tag == "%":
            n = int(rest)
            pairs = []
            for _ in range(n):
                k = self.read_tagged()
                v = self.read_tagged()
                pairs.append((k, v))
            return ("%", pairs)
        if tag == "~":
            n = int(rest)
            return ("~", [self.read_tagged() for _ in range(n)])
        if tag == ">":
            n = int(rest)
            return (">", [self.read_tagged() for _ in range(n)])
        if tag == "_":
            return ("_", None)
        if tag == "#":
            return ("#", rest == b"t")
        if tag == ",":
            return (",", float(rest))
        if tag == "=":
            n = int(rest)
            return ("=", self._readbytes(n))
        raise RespError(f"unknown RESP tag: {tag!r} line={line!r}")

    def cmd_raw(self, *parts):
        self.sock.sendall(encode_cmd(*parts))
        return self.read_tagged()

    def cmd(self, *parts):
        tag, val = self.cmd_raw(*parts)
        if tag == "-":
            raise RespError(val.decode("utf-8", errors="replace"))
        return val

    def pipeline_raw(self, cmds):
        payload = b"".join(encode_cmd(*c) for c in cmds)
        self.sock.sendall(payload)
        return [self.read_tagged() for _ in cmds]


def read_rss_mib(pid):
    try:
        with open(f"/proc/{pid}/status", "r", encoding="utf-8") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    kb = int(line.split()[1])
                    return kb / 1024.0
    except OSError:
        pass
    return 0.0


def read_cgroup_oom_kills(pid):
    try:
        with open(f"/proc/{pid}/cgroup", "r", encoding="utf-8") as f:
            lines = f.read().splitlines()
        for line in lines:
            parts = line.split(":", 2)
            if len(parts) == 3:
                cg_path = parts[2].strip()
                ev = os.path.join("/sys/fs/cgroup", cg_path.lstrip("/"), "memory.events")
                if os.path.isfile(ev):
                    with open(ev, "r", encoding="utf-8") as ef:
                        for el in ef:
                            if el.startswith("oom_kill "):
                                return int(el.split()[1])
    except OSError:
        pass
    return 0


def parse_metric(mgmt_port, metric_name):
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{mgmt_port}/metrics", timeout=2.0) as r:
            body = r.read().decode("utf-8", errors="replace")
        for line in body.splitlines():
            if line.startswith(metric_name + " ") or line.startswith(metric_name + "{"):
                toks = line.split()
                if len(toks) >= 2:
                    return float(toks[-1])
    except Exception:
        pass
    return None


def write_yaml(path, port, mgmt_port, data_dir, mem_limit_bytes, fsync_policy="EVERY_SEC",
               wal_shards=4, wal_seg_bytes=8388608, block_cache_blocks=2048,
               compaction_rate_mbps=0):
    yaml = f"""server:
  host: 127.0.0.1
  port: {port}
  max-clients: 256
  timeout-seconds: 0
worker:
  shard-count: 8
  flush-workers: 1
  migration-workers: 2
memory:
  limit: {mem_limit_bytes}
wal:
  fsync-policy: {fsync_policy}
  max-segment-bytes: {wal_seg_bytes}
  shards: {wal_shards}
  io-mode: auto
  preallocate: true
  batch-max-entries: 64
cache:
  block-size: {block_cache_blocks}
  hotkey-window-ms: 1000
  hotkey-threshold: 1000
  max-hot-keys: 1024
  hotkey-cache-ttl-ms: 500
  eviction-decay-interval-ms: 60000
  max-evictions-per-cycle: 1024
  eviction-policy: sampled-lfu
  eviction-samples: 16
tiering:
  low-watermark: 0.65
  high-watermark: 0.80
  critical-watermark: 0.92
  backpressure-timeout-ms: 5000
  drain-timeout-ms: 5000
storage:
  data-dir: {data_dir}
  sstable-format-version: 2
  sstable-compression: lz4
  sstable-restart-interval: 8
  cold-zero-copy: true
  compaction-rate-limit-mbps: {compaction_rate_mbps}
observability:
  management-port: {mgmt_port}
  slowlog-threshold-micros: 50000
  slowlog-max-len: 128
"""
    with open(path, "w", encoding="utf-8") as f:
        f.write(yaml)


class ServerProc:
    def __init__(self, name, jar, run_dir, port, mgmt_port, mem_limit_bytes,
                 xms="256m", xmx="512m", fsync_policy="EVERY_SEC",
                 wal_shards=4, wal_seg_bytes=8388608, compaction_rate_mbps=0,
                 data_dir=None, gc_mode="zgc", extra_env=None, cgroup_prefix=None):
        self.name = name
        self.jar = jar
        self.work_dir = os.path.join(run_dir, name)
        os.makedirs(self.work_dir, exist_ok=True)
        self.data_dir = data_dir or os.path.join(self.work_dir, "data")
        os.makedirs(self.data_dir, exist_ok=True)
        self.cfg_path = os.path.join(self.work_dir, "application.yaml")
        self.log_path = os.path.join(self.work_dir, "server.log")
        self.port = port
        self.mgmt_port = mgmt_port
        self.gc_mode = gc_mode
        self.xms = xms
        self.xmx = xmx
        self.extra_env = extra_env or {}
        self.cgroup_prefix = cgroup_prefix or []
        self.proc = None
        self.log_fh = None
        write_yaml(self.cfg_path, port, mgmt_port, self.data_dir, mem_limit_bytes,
                   fsync_policy=fsync_policy, wal_shards=wal_shards,
                   wal_seg_bytes=wal_seg_bytes, compaction_rate_mbps=compaction_rate_mbps)

    def _build_cmd(self):
        if self.gc_mode == "g1":
            gc_flags = [
                "-XX:+UseG1GC",
                "-XX:MaxGCPauseMillis=20",
                "-XX:MinHeapFreeRatio=15",
                "-XX:MaxHeapFreeRatio=30",
            ]
        else:
            gc_flags = ["-XX:+UseZGC"]
        java_cmd = [
            "java",
            *gc_flags,
            f"-Xms{self.xms}",
            f"-Xmx{self.xmx}",
            "-Dio.netty.allocator.type=pooled",
            "--enable-native-access=ALL-UNNAMED",
            "--sun-misc-unsafe-memory-access=allow",
            "-jar", self.jar,
            "--config", self.cfg_path,
        ]
        return [*self.cgroup_prefix, *java_cmd]

    def start(self, wait_sec=45.0):
        env = os.environ.copy()
        env.update(self.extra_env)
        self.log_fh = open(self.log_path, "a", encoding="utf-8")
        self.proc = subprocess.Popen(
            self._build_cmd(),
            stdout=self.log_fh,
            stderr=subprocess.STDOUT,
            env=env,
            start_new_session=True,
        )
        deadline = time.monotonic() + wait_sec
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError(f"server {self.name} exited early rc={self.proc.returncode}")
            ready = False
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{self.mgmt_port}/readyz", timeout=1.0) as r:
                    if r.status == 200:
                        ready = True
            except Exception:
                pass
            if ready:
                try:
                    s = socket.create_connection(("127.0.0.1", self.port), timeout=1.0)
                    s.close()
                    return
                except OSError:
                    pass
            time.sleep(0.2)
        raise TimeoutError(f"server {self.name} timed out waiting for /readyz")

    def java_pid(self):
        # Resolve actual JVM PID even when wrapped by sudo/systemd-run
        needle = self.cfg_path.encode("utf-8")
        try:
            for entry in os.listdir("/proc"):
                if not entry.isdigit():
                    continue
                try:
                    with open(f"/proc/{entry}/cmdline", "rb") as f:
                        cmd = f.read()
                    if needle in cmd and b"java" in cmd:
                        return int(entry)
                except OSError:
                    continue
        except OSError:
            pass
        return self.proc.pid if self.proc is not None else 0

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def _signal_proc(self, sig):
        jpid = self.java_pid()
        use_sudo = bool(self.cgroup_prefix) and self.cgroup_prefix[0] == "sudo"
        try:
            os.killpg(os.getpgid(self.proc.pid), sig)
        except PermissionError:
            if use_sudo:
                subprocess.run(["sudo", "-n", "kill", f"-{int(sig)}", str(jpid)],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except OSError:
            try:
                self.proc.send_signal(sig)
            except PermissionError:
                if use_sudo:
                    subprocess.run(["sudo", "-n", "kill", f"-{int(sig)}", str(jpid)],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except OSError:
                pass

    def stop(self, sig=signal.SIGTERM, wait_sec=10.0):
        if self.proc is None:
            return
        try:
            if self.proc.poll() is None:
                self._signal_proc(sig)
                try:
                    self.proc.wait(timeout=wait_sec)
                except subprocess.TimeoutExpired:
                    self._signal_proc(signal.SIGKILL)
                    self.proc.wait(timeout=5.0)
        finally:
            if self.log_fh is not None:
                try:
                    self.log_fh.close()
                except OSError:
                    pass
                self.log_fh = None

    def kill9(self):
        if self.proc is None:
            return
        try:
            if self.proc.poll() is None:
                self._signal_proc(signal.SIGKILL)
                self.proc.wait(timeout=5.0)
        finally:
            if self.log_fh is not None:
                try:
                    self.log_fh.close()
                except OSError:
                    pass
                self.log_fh = None

    def wait_cold_sst(self, min_sst=1, timeout_sec=20.0):
        cold_dir = os.path.join(self.data_dir, "cold")
        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            ssts = glob.glob(os.path.join(cold_dir, "*.sst"))
            if len(ssts) >= min_sst:
                return len(ssts)
            time.sleep(0.25)
        return len(glob.glob(os.path.join(cold_dir, "*.sst")))

    def log_tail(self, lines=20):
        try:
            with open(self.log_path, "r", encoding="utf-8", errors="replace") as f:
                return "".join(f.readlines()[-lines:])
        except OSError:
            return ""


def make_incomp_pool(size_bytes=4 * 1024 * 1024):
    return os.urandom(size_bytes)


def payload_from_pool(pool, idx, length):
    plen = len(pool)
    off = (idx * 2654435761) % max(1, plen - length)
    hdr = struct.pack("<QQ", idx & 0xFFFFFFFFFFFFFFFF, (idx * 11400714819323198485) & 0xFFFFFFFFFFFFFFFF)
    if length <= 16:
        return hdr[:length]
    return hdr + pool[off + 16:off + length]


def percentile(vals, pct):
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = min(len(s) - 1, max(0, int(round((pct / 100.0) * (len(s) - 1)))))
    return s[idx]


def check_systemd_scope(cpu_quota="100%", mem_max="1G"):
    if shutil.which("systemd-run") is None:
        return None
    base = ["systemd-run", "--scope", "-q", f"-p", f"MemoryMax={mem_max}",
            "-p", "MemorySwapMax=0", "-p", f"CPUQuota={cpu_quota}"]
    candidates = []
    if os.geteuid() == 0:
        candidates.append(base)
    else:
        candidates.append(["sudo", "-n", *base])
        candidates.append(["systemd-run", "--user", "--scope", "-q",
                           "-p", f"MemoryMax={mem_max}", "-p", "MemorySwapMax=0",
                           "-p", f"CPUQuota={cpu_quota}"])
    for cmd in candidates:
        try:
            r = subprocess.run([*cmd, "true"], stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=5)
            if r.returncode == 0:
                return cmd
        except Exception:
            pass
    return None


def priv_prefix():
    if os.geteuid() == 0:
        return []
    try:
        r = subprocess.run(["sudo", "-n", "true"], stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=3)
        if r.returncode == 0:
            return ["sudo", "-n"]
    except Exception:
        pass
    return None


# ---------------- QUICK SUITE: ESSD ----------------

def run_essd_health_basic(port, mgmt_port):
    c = RespClient("127.0.0.1", port, timeout=5.0)
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{mgmt_port}/readyz", timeout=2.0) as r:
            assert r.status == 200, f"readyz={r.status}"
        assert c.cmd("PING") == b"PONG"
        assert c.cmd("SET", "gate:basic", "hello") == b"OK"
        assert c.cmd("GET", "gate:basic") == b"hello"
        assert c.cmd("DEL", "gate:basic") == 1
        assert c.cmd("GET", "gate:basic") is None
        bk = b"gate:bin:\x00\x01"
        bv = b"\x00\x80\xfe\xff\r\nend"
        assert c.cmd("SET", bk, bv) == b"OK"
        assert c.cmd("GET", bk) == bv
        assert c.cmd("DEL", bk) == 1
        info_tag, info_val = c.cmd_raw("INFO", "tiering")
        assert info_tag == "$" and info_val is not None and len(info_val) > 0, "INFO tiering empty"
        return ("PASS", f"readyz=200 ping=PONG binary=ok info_bytes={len(info_val)}")
    except Exception as e:
        return ("FAIL", str(e))
    finally:
        c.close()


def run_essd_client_compat(port):
    passed = 0
    total = 7
    fails = []

    def sub(name, fn):
        nonlocal passed
        try:
            fn()
            passed += 1
        except Exception as e:
            fails.append(f"{name}:{type(e).__name__}")

    def t_hello3():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            tag, pairs = c.cmd_raw("HELLO", "3")
            assert tag == "%", f"expected map got {tag}"
            kv = {}
            for k, v in pairs:
                if k[1] is not None:
                    kv[k[1]] = v
            assert kv.get(b"proto") == (":", 3), f"bad proto={kv.get(b'proto')}"
            ver = kv.get(b"version")
            assert ver is not None and ver[1] not in (None, b"", b"3.4.0"), f"bad version={ver}"
        finally:
            c.close()

    def t_subscribe():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            tag, arr = c.cmd_raw("SUBSCRIBE", "gate:ch1")
            assert tag == "*" and isinstance(arr, list) and len(arr) == 3, f"bad shape={tag}/{arr}"
            assert isinstance(arr[0][1], bytes) and arr[0][1].lower() == b"subscribe"
            assert arr[1][1] == b"gate:ch1"
            assert arr[2] == (":", 1)
        finally:
            c.close()

    def t_set_nx_px():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            c.cmd_raw("DEL", "gate:nx")
            r1 = c.cmd_raw("SET", "gate:nx", "v1", "NX", "PX", "5000")
            assert r1 == ("+", b"OK"), f"first={r1}"
            r2 = c.cmd_raw("SET", "gate:nx", "v2", "NX", "PX", "5000")
            assert r2 in (("$", None), ("_", None)), f"dup={r2}"
            assert c.cmd("GET", "gate:nx") == b"v1"
        finally:
            c.cmd_raw("DEL", "gate:nx")
            c.close()

    def t_select():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            assert c.cmd_raw("SELECT", "0") == ("+", b"OK")
            r1 = c.cmd_raw("SELECT", "1")
            assert r1[0] == "-", f"SELECT 1={r1}"
        finally:
            c.close()

    def t_client_name():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            assert c.cmd_raw("CLIENT", "SETNAME", "gate-c") == ("+", b"OK")
            assert c.cmd_raw("CLIENT", "GETNAME") == ("$", b"gate-c")
        finally:
            c.close()

    def t_config_appendonly():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            tag, arr = c.cmd_raw("CONFIG", "GET", "appendonly")
            assert tag == "*" and isinstance(arr, list) and len(arr) >= 2
            assert isinstance(arr[0][1], bytes) and arr[0][1].lower() == b"appendonly"
            assert arr[1][1] is not None and len(arr[1][1]) > 0
        finally:
            c.close()

    def t_unlink_zscan():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            c.cmd("SET", "gate:u1", "1")
            assert c.cmd_raw("UNLINK", "gate:u1") == (":", 1)
            c.cmd_raw("DEL", "gate:z")
            c.cmd("ZADD", "gate:z", "1", "m1", "2", "m2")
            tag, arr = c.cmd_raw("ZSCAN", "gate:z", "0")
            assert tag == "*" and isinstance(arr, list) and len(arr) == 2
        finally:
            c.cmd_raw("DEL", "gate:u1", "gate:z")
            c.close()

    sub("hello3", t_hello3)
    sub("subscribe", t_subscribe)
    sub("set_nx_px", t_set_nx_px)
    sub("select", t_select)
    sub("client_name", t_client_name)
    sub("config_aof", t_config_appendonly)
    sub("unlink_zscan", t_unlink_zscan)

    status = "PASS" if passed == total else "FAIL"
    detail = f"{passed}/{total} passed"
    if fails:
        detail += " failed=" + ",".join(fails)
    return (status, detail)


def run_essd_security_poc(port):
    passed = 0
    total = 5
    fails = []

    def sub(name, fn):
        nonlocal passed
        try:
            fn()
            passed += 1
        except Exception as e:
            fails.append(f"{name}:{type(e).__name__}")

    def t_acl_order():
        admin = RespClient("127.0.0.1", port, timeout=4.0)
        user = None
        try:
            admin.cmd("ACL", "SETUSER", "gateu", "on", ">pass123", "~app:*", "+get", "+config", "-@admin")
            user = RespClient("127.0.0.1", port, timeout=4.0)
            user.cmd("AUTH", "gateu", "pass123")
            tag, val = user.cmd_raw("CONFIG", "GET", "save")
            assert tag == "-", f"CONFIG allowed: {tag}/{val}"
            up = val.upper()
            assert up.startswith(b"NOPERM") or up.startswith(b"ERR"), f"unexpected err: {val}"
        finally:
            if user is not None:
                user.close()
            try:
                admin.cmd_raw("ACL", "DELUSER", "gateu")
            except Exception:
                pass
            admin.close()

    def t_blpop_disconnect():
        c_b = RespClient("127.0.0.1", port, timeout=4.0)
        c_a = None
        try:
            c_b.cmd_raw("DEL", "gate:blpop")
            c_a = RespClient("127.0.0.1", port, timeout=4.0)
            c_a.sock.sendall(encode_cmd("BLPOP", "gate:blpop", "5"))
            time.sleep(0.10)
            c_a.close(rst=True)
            c_a = None
            time.sleep(0.20)
            c_b.cmd("LPUSH", "gate:blpop", "item1")
            time.sleep(0.30)
            llen = c_b.cmd("LLEN", "gate:blpop")
            val = c_b.cmd("LPOP", "gate:blpop")
            assert llen == 1 and val == b"item1", f"llen={llen} val={val}"
        finally:
            if c_a is not None:
                c_a.close(rst=True)
            try:
                c_b.cmd_raw("DEL", "gate:blpop")
            except Exception:
                pass
            c_b.close()

    def t_mget_getdel_type():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            c.cmd_raw("DEL", "gate:h")
            c.cmd("HSET", "gate:h", "f1", "secret_val")
            tag, arr = c.cmd_raw("MGET", "gate:h")
            assert tag == "*" and isinstance(arr, list) and len(arr) == 1
            elem_tag, elem_val = arr[0]
            if elem_val is not None:
                assert b"TK\x01" not in elem_val and b"secret_val" not in elem_val, "MGET leaked hash bytes"
            assert elem_tag == "$" and elem_val is None, f"MGET non-string={arr[0]}"
            gd_tag, gd_val = c.cmd_raw("GETDEL", "gate:h")
            assert gd_tag == "-" and b"WRONGTYPE" in gd_val.upper(), f"GETDEL={gd_tag}/{gd_val}"
            assert c.cmd("HGET", "gate:h", "f1") == b"secret_val"
        finally:
            try:
                c.cmd_raw("DEL", "gate:h")
            except Exception:
                pass
            c.close()

    def t_setrange_limit():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            c.cmd_raw("DEL", "gate:sr")
            tag, val = c.cmd_raw("SETRANGE", "gate:sr", "67108864", "x")
            assert tag == "-", f"SETRANGE 64MiB allowed: {tag}/{val}"
        finally:
            try:
                c.cmd_raw("DEL", "gate:sr")
            except Exception:
                pass
            c.close()

    def t_srandmember_bound():
        c = RespClient("127.0.0.1", port, timeout=4.0)
        try:
            c.cmd_raw("DEL", "gate:s")
            c.cmd("SADD", "gate:s", "a", "b")
            tag, val = c.cmd_raw("SRANDMEMBER", "gate:s", "-10000")
            if tag == "-":
                return
            assert tag == "*" and isinstance(val, list) and len(val) < 10000, f"unbounded len={len(val) if isinstance(val, list) else val}"
        finally:
            try:
                c.cmd_raw("DEL", "gate:s")
            except Exception:
                pass
            c.close()

    sub("acl_order", t_acl_order)
    sub("blpop_disconnect", t_blpop_disconnect)
    sub("mget_getdel_type", t_mget_getdel_type)
    sub("setrange_limit", t_setrange_limit)
    sub("srandmember_bound", t_srandmember_bound)

    status = "PASS" if passed == total else "FAIL"
    detail = f"{passed}/{total} passed"
    if fails:
        detail += " failed=" + ",".join(fails)
    return (status, detail)


def run_essd_slow_consumer_guard(jar, run_dir):
    port, mgmt = 17380, 19701
    srv = ServerProc("slow-guard", jar, run_dir, port, mgmt,
                     mem_limit_bytes=32 * 1024 * 1024, xms="256m", xmx="512m",
                     wal_seg_bytes=4 * 1024 * 1024)
    socks = []
    try:
        srv.start()
        c = RespClient("127.0.0.1", port, timeout=5.0)
        c.cmd("SET", "gate:big64k", b"B" * 65536)
        c.close()
        time.sleep(0.2)
        base_rss = read_rss_mib(srv.java_pid())
        peak_rss = base_rss
        req_batch = encode_cmd("GET", "gate:big64k") * 64
        for _ in range(16):
            s = socket.create_connection(("127.0.0.1", port), timeout=3.0)
            s.setblocking(False)
            socks.append(s)
        aborted = False
        t0 = time.monotonic()
        next_sample = t0 + 0.2
        pending = [bytearray() for _ in socks]
        while time.monotonic() - t0 < 3.0:
            any_sent = False
            for i, s in enumerate(socks):
                if len(pending[i]) < len(req_batch):
                    pending[i].extend(req_batch)
                try:
                    sent = s.send(pending[i])
                    if sent > 0:
                        del pending[i][:sent]
                        any_sent = True
                except BlockingIOError:
                    pass
                except OSError:
                    pass
            now = time.monotonic()
            if now >= next_sample:
                rss = read_rss_mib(srv.java_pid())
                if rss > peak_rss:
                    peak_rss = rss
                if (rss - base_rss) >= 256.0:
                    aborted = True
                    break
                next_sample = now + 0.2
            if not any_sent:
                time.sleep(0.01)
        for s in socks:
            try:
                s.close()
            except OSError:
                pass
        socks.clear()
        time.sleep(0.25)
        after_rss = read_rss_mib(srv.java_pid())
        alive = srv.alive()
        ping_ok = False
        if alive:
            for _ in range(10):
                try:
                    pc = RespClient("127.0.0.1", port, timeout=1.5)
                    ping_ok = (pc.cmd("PING") == b"PONG")
                    pc.close()
                    if ping_ok:
                        break
                except Exception:
                    time.sleep(0.2)
        delta = peak_rss - base_rss
        ok = (not aborted) and (delta < 128.0) and alive and ping_ok
        detail = (f"base_rss={base_rss:.0f}MiB peak_rss={peak_rss:.0f}MiB "
                  f"delta={delta:+.0f}MiB after={after_rss:.0f}MiB "
                  f"cutoff={int(aborted)} alive={int(alive)} ping={int(ping_ok)}")
        return ("PASS" if ok else "FAIL", detail)
    except Exception as e:
        return ("FAIL", str(e))
    finally:
        for s in socks:
            try:
                s.close()
            except OSError:
                pass
        srv.stop()


def run_essd_cold_redteam_21(jar, run_dir):
    port, mgmt = 17381, 19702
    srv = ServerProc("cold-rt21", jar, run_dir, port, mgmt,
                     mem_limit_bytes=2 * 1024 * 1024, xms="256m", xmx="512m",
                     wal_seg_bytes=4 * 1024 * 1024, compaction_rate_mbps=0)
    passed = 0
    total = 21
    fails = []
    bin_val = b"\x00\x80\xfe\xff\r\nrt"

    def chk(num, name, fn):
        nonlocal passed
        try:
            fn()
            passed += 1
        except Exception as e:
            fails.append(f"#{num}:{name}:{type(e).__name__}")

    try:
        srv.start()
        c = RespClient("127.0.0.1", port, timeout=8.0)
        # Write target keys first so they age out to cold SSTables
        c.cmd("SET", "rt:get", "cold_hit_val")
        c.cmd("SET", "rt:exists", "exists_val")
        c.cmd("SET", "rt:del", "to_delete")
        c.cmd("SET", "rt:ovw", "old_v")
        c.cmd("SET", "rt:append", "base")
        c.cmd("SET", "rt:incr", "100")
        c.cmd("SET", "rt:decr", "50")
        c.cmd("SET", "rt:exp", "expire_me")
        c.cmd("SET", "rt:persist", "keep")
        c.cmd("SET", "rt:getset", "v1")
        c.cmd("SET", "rt:getdel", "gd_v1")
        c.cmd("SET", "rt:str", "abcdefghij")
        c.cmd("SET", "rt:mget_c", "cold_v")
        c.cmd("SET", "rt:wt_str", "not_a_hash")
        c.cmd("SET", "rt:bin", bin_val)
        c.cmd("HSET", "rt:hash", "f1", "v1", "f2", "v2")
        c.cmd("RPUSH", "rt:list", "a", "b", "c")
        c.cmd("SADD", "rt:set", "s1", "s2")
        c.cmd("ZADD", "rt:zset", "1.5", "m1", "2.5", "m2")
        c.cmd("SET", "rt:rst_del", "old_del")
        c.cmd("SET", "rt:rst_ovw", "old_ovw")

        # Write ~6 MiB of 4 KiB filler keys to force cold SSTable flush
        pool = make_incomp_pool(512 * 1024)
        batch = []
        for i in range(1536):
            batch.append(("SET", f"rt:fill:{i:04d}", payload_from_pool(pool, i, 4096)))
            if len(batch) == 64:
                c.pipeline_raw(batch)
                batch.clear()
        if batch:
            c.pipeline_raw(batch)

        sst_cnt = srv.wait_cold_sst(min_sst=1, timeout_sec=25.0)
        if sst_cnt < 1:
            for i in range(1536, 2560):
                c.cmd("SET", f"rt:fill:{i:04d}", payload_from_pool(pool, i, 4096))
            sst_cnt = srv.wait_cold_sst(min_sst=1, timeout_sec=20.0)
        assert sst_cnt >= 1, f"cold sst not flushed (sst={sst_cnt})"
        time.sleep(0.5)

        chk(1, "cold_get", lambda: (_assert_eq(c.cmd("GET", "rt:get"), b"cold_hit_val")))
        chk(2, "cold_exists", lambda: (_assert_eq(c.cmd("EXISTS", "rt:exists"), 1)))

        def t3():
            _assert_eq(c.cmd("DEL", "rt:del"), 1)
            _assert_eq(c.cmd("GET", "rt:del"), None)
            _assert_eq(c.cmd("EXISTS", "rt:del"), 0)
        chk(3, "cold_del", t3)

        def t4():
            _assert_eq(c.cmd("SET", "rt:ovw", "new_v"), b"OK")
            _assert_eq(c.cmd("GET", "rt:ovw"), b"new_v")
        chk(4, "cold_overwrite", t4)

        def t5():
            _assert_eq(c.cmd("APPEND", "rt:append", "_tail"), 9)
            _assert_eq(c.cmd("GET", "rt:append"), b"base_tail")
        chk(5, "cold_append", t5)

        def t6():
            _assert_eq(c.cmd("INCR", "rt:incr"), 101)
            _assert_eq(c.cmd("DECR", "rt:decr"), 49)
        chk(6, "cold_incr_decr", t6)

        def t7():
            _assert_eq(c.cmd("EXPIRE", "rt:exp", "1"), 1)
            ttl = c.cmd("TTL", "rt:exp")
            assert 0 <= ttl <= 1, f"ttl={ttl}"
            time.sleep(1.3)
            _assert_eq(c.cmd("GET", "rt:exp"), None)
            _assert_eq(c.cmd("EXISTS", "rt:exp"), 0)
        chk(7, "cold_expire_ttl", t7)

        def t8():
            _assert_eq(c.cmd("EXPIRE", "rt:persist", "60"), 1)
            _assert_eq(c.cmd("PERSIST", "rt:persist"), 1)
            _assert_eq(c.cmd("TTL", "rt:persist"), -1)
            _assert_eq(c.cmd("GET", "rt:persist"), b"keep")
        chk(8, "cold_persist", t8)

        def t9():
            _assert_eq(c.cmd("GETSET", "rt:getset", "v2"), b"v1")
            _assert_eq(c.cmd("GET", "rt:getset"), b"v2")
            _assert_eq(c.cmd("GETDEL", "rt:getdel"), b"gd_v1")
            _assert_eq(c.cmd("GET", "rt:getdel"), None)
        chk(9, "cold_getset_getdel", t9)

        def t10():
            _assert_eq(c.cmd("STRLEN", "rt:str"), 10)
            _assert_eq(c.cmd("GETRANGE", "rt:str", "2", "5"), b"cdef")
        chk(10, "cold_strlen_range", t10)

        def t11():
            _assert_eq(c.cmd("SET", "rt:mget_h", "hot_v"), b"OK")
            res = c.cmd("MGET", "rt:mget_h", "rt:mget_c", "rt:mget_missing")
            vals = [x[1] for x in res]
            _assert_eq(vals, [b"hot_v", b"cold_v", None])
        chk(11, "cold_mget", t11)

        def t12():
            _assert_eq(c.cmd("HSET", "rt:hash", "f3", "v3"), 1)
            _assert_eq(c.cmd("HGET", "rt:hash", "f1"), b"v1")
            flat = [x[1] for x in c.cmd("HGETALL", "rt:hash")]
            d = dict(zip(flat[0::2], flat[1::2]))
            _assert_eq(d, {b"f1": b"v1", b"f2": b"v2", b"f3": b"v3"})
            _assert_eq(c.cmd("HDEL", "rt:hash", "f2"), 1)
            _assert_eq(c.cmd("HGET", "rt:hash", "f2"), None)
        chk(12, "cold_hash", t12)

        def t13():
            _assert_eq(c.cmd("RPUSH", "rt:list", "d"), 4)
            lr = [x[1] for x in c.cmd("LRANGE", "rt:list", "0", "-1")]
            _assert_eq(lr, [b"a", b"b", b"c", b"d"])
            _assert_eq(c.cmd("LPOP", "rt:list"), b"a")
        chk(13, "cold_list", t13)

        def t14():
            added = c.cmd("SADD", "rt:set", "s3")
            assert isinstance(added, int) and added >= 1, f"sadd={added}"
            sm = {x[1] for x in c.cmd("SMEMBERS", "rt:set")}
            _assert_eq(sm, {b"s1", b"s2", b"s3"})
            _assert_eq(c.cmd("SISMEMBER", "rt:set", "s1"), 1)
            _assert_eq(c.cmd("SCARD", "rt:set"), 3)
        chk(14, "cold_set", t14)

        def t15():
            _assert_eq(c.cmd("ZADD", "rt:zset", "3.5", "m3"), 1)
            zr = [x[1] for x in c.cmd("ZRANGE", "rt:zset", "0", "-1")]
            _assert_eq(zr, [b"m1", b"m2", b"m3"])
            _assert_eq(float(c.cmd("ZSCORE", "rt:zset", "m1")), 1.5)
        chk(15, "cold_zset", t15)

        def t16():
            _assert_eq(c.cmd("TYPE", "rt:get"), b"string")
            _assert_eq(c.cmd("TYPE", "rt:hash"), b"hash")
            _assert_eq(c.cmd("TYPE", "rt:list"), b"list")
            _assert_eq(c.cmd("TYPE", "rt:set"), b"set")
            _assert_eq(c.cmd("TYPE", "rt:zset"), b"zset")
        chk(16, "cold_type", t16)

        def t17():
            for args in (("HSET", "rt:wt_str", "f", "v"), ("GET", "rt:hash"), ("LPUSH", "rt:set", "x")):
                tag, val = c.cmd_raw(*args)
                assert tag == "-" and b"WRONGTYPE" in val.upper(), f"{args}={tag}/{val}"
        chk(17, "cold_wrongtype", t17)

        def t18():
            seen = []
            cur = b"0"
            for _ in range(500):
                res = c.cmd("SCAN", cur, "MATCH", "rt:*", "COUNT", "200")
                cur = res[0][1]
                for item in res[1][1]:
                    seen.append(item[1])
                if cur == b"0":
                    break
            assert cur == b"0", "scan did not converge"
            assert len(seen) == len(set(seen)), "scan returned duplicate keys"
            ss = set(seen)
            assert b"rt:get" in ss, "scan missing rt:get"
            assert b"rt:del" not in ss, "scan leaked deleted rt:del"
            assert b"rt:exp" not in ss, "scan leaked expired rt:exp"
        chk(18, "cold_scan_nodup", t18)

        # Prepare restart checks (#19 & #20)
        _assert_eq(c.cmd("DEL", "rt:rst_del"), 1)
        _assert_eq(c.cmd("SET", "rt:rst_ovw", "new_rst"), b"OK")
        c.close()
        srv.stop(sig=signal.SIGTERM, wait_sec=15.0)
        srv.start(wait_sec=45.0)
        c = RespClient("127.0.0.1", port, timeout=8.0)

        def t19():
            _assert_eq(c.cmd("GET", "rt:rst_del"), None)
            _assert_eq(c.cmd("GET", "rt:rst_ovw"), b"new_rst")
        chk(19, "cold_restart_tombstone", t19)

        chk(20, "cold_binary_safe", lambda: (_assert_eq(c.cmd("GET", "rt:bin"), bin_val)))

        def t21():
            _assert_eq(c.cmd("FLUSHALL"), b"OK")
            _assert_eq(c.cmd("DBSIZE"), 0)
            _assert_eq(c.cmd("GET", "rt:get"), None)
            _assert_eq(c.cmd("GET", "rt:rst_ovw"), None)
        chk(21, "cold_flushall", t21)

        c.close()
        status = "PASS" if passed == total else "FAIL"
        detail = f"{passed}/{total} passed sst={sst_cnt}"
        if fails:
            detail += " failed=" + ",".join(fails)
        return (status, detail)
    except Exception as e:
        return ("FAIL", f"{passed}/{total} passed err={e}")
    finally:
        srv.stop()


def _assert_eq(a, b):
    if a != b:
        raise AssertionError(f"expected {b!r} got {a!r}")


def run_essd_tmpfs_enospc(jar, run_dir):
    pfx = priv_prefix()
    if pfx is None:
        return ("SKIP(no-cap)", "requires root or passwordless sudo for tmpfs mount")
    mnt = os.path.join(run_dir, "enospc-mnt")
    os.makedirs(mnt, exist_ok=True)
    port, mgmt = 17382, 19703
    srv = None
    mounted = False
    try:
        subprocess.run([*pfx, "mount", "-t", "tmpfs", "-o", "size=32m", "tmpfs", mnt],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        mounted = True
        data_dir = os.path.join(mnt, "data")
        if pfx:
            os.makedirs(data_dir, exist_ok=True)
            uid = os.getuid()
            gid = os.getgid()
            subprocess.run([*pfx, "chown", "-R", f"{uid}:{gid}", mnt],
                           check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        else:
            os.makedirs(data_dir, exist_ok=True)
        srv = ServerProc("enospc", jar, run_dir, port, mgmt,
                         mem_limit_bytes=8 * 1024 * 1024, xms="256m", xmx="512m",
                         wal_shards=4, wal_seg_bytes=4 * 1024 * 1024, data_dir=data_dir)
        srv.start()
        c = RespClient("127.0.0.1", port, timeout=5.0)
        c.cmd("SET", "canary:0", "SAFE_CANARY_VALUE")
        got_err = False
        err_msg = ""
        writes = 0
        t0 = time.monotonic()
        while writes < 2000 and (time.monotonic() - t0) < 25.0:
            tag, val = c.cmd_raw("SET", f"fill:{writes}", os.urandom(65536))
            if tag == "-":
                got_err = True
                err_msg = val.decode("utf-8", errors="replace")[:60]
                break
            writes += 1
        alive = srv.alive()
        ping_ok = False
        canary_ok = False
        try:
            ping_ok = (c.cmd("PING") == b"PONG")
            canary_ok = (c.cmd("GET", "canary:0") == b"SAFE_CANARY_VALUE")
        except Exception:
            pass
        c.close()
        time.sleep(0.2)
        log_hits = 0
        pat = re.compile(r"\b(ERROR|WARN)\b.*(WAL|ENOSPC|No space|append failed|disk)", re.IGNORECASE)
        try:
            with open(srv.log_path, "r", encoding="utf-8", errors="replace") as f:
                for line in f:
                    if pat.search(line):
                        log_hits += 1
        except OSError:
            pass
        ok = got_err and alive and ping_ok and canary_ok and (log_hits >= 1)
        detail = (f"writes={writes} got_err={int(got_err)} alive={int(alive)} "
                  f"ping={int(ping_ok)} canary={int(canary_ok)} log_errors={log_hits}")
        if err_msg:
            detail += f" err='{err_msg}'"
        return ("PASS" if ok else "FAIL", detail)
    except Exception as e:
        return ("FAIL", str(e))
    finally:
        if srv is not None:
            srv.stop()
        if mounted:
            subprocess.run([*pfx, "umount", "-f", mnt],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            r = subprocess.run(["grep", "-qs", f" {mnt} ", "/proc/mounts"])
            if r.returncode == 0:
                subprocess.run([*pfx, "umount", "-l", mnt],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def run_essd_1c1g_short_limit(jar, run_dir):
    scope = check_systemd_scope(cpu_quota="100%", mem_max="1G")
    if scope is None:
        return ("SKIP(no-systemd-run)", "systemd-run scope unavailable")
    port, mgmt = 17383, 19704
    srv = ServerProc("limit-1c1g", jar, run_dir, port, mgmt,
                     mem_limit_bytes=33554432, xms="256m", xmx="512m",
                     wal_shards=4, wal_seg_bytes=8 * 1024 * 1024,
                     gc_mode="zgc", cgroup_prefix=scope)
    stop_mon = threading.Event()
    peak_rss = [0.0]
    peak_oom = [0]

    def mon():
        while not stop_mon.is_set():
            if srv.proc is not None:
                jpid = srv.java_pid()
                r = read_rss_mib(jpid)
                if r > peak_rss[0]:
                    peak_rss[0] = r
                o = read_cgroup_oom_kills(jpid)
                if o > peak_oom[0]:
                    peak_oom[0] = o
            time.sleep(0.5)

    try:
        srv.start()
        mt = threading.Thread(target=mon, daemon=True)
        mt.start()
        pool = make_incomp_pool(4 * 1024 * 1024)
        # Write ~380 MiB (97280 x 4KiB) or up to 20s max
        target_keys = 97280
        written = 0
        c = RespClient("127.0.0.1", port, timeout=10.0)
        t0 = time.monotonic()
        while written < target_keys and (time.monotonic() - t0) < 20.0:
            batch = []
            for _ in range(32):
                if written >= target_keys:
                    break
                batch.append(("SET", f"cg:{written}", payload_from_pool(pool, written, 4096)))
                written += 1
            c.pipeline_raw(batch)
        c.close()

        # Short 5s mixed probe (4 threads, 80R/20W)
        lats = []
        ops_lock = threading.Lock()
        errors = [0]
        probe_end = time.monotonic() + 5.0
        probe_t0 = time.monotonic()

        def worker(tid):
            lc = None
            local_lats = []
            local_err = 0
            idx = tid * 1000003
            try:
                lc = RespClient("127.0.0.1", port, timeout=10.0)
                while time.monotonic() < probe_end:
                    idx = (idx * 1664525 + 1013904223) & 0xFFFFFFFF
                    k = idx % max(1, written)
                    s = time.monotonic()
                    if (idx % 10) < 8:
                        lc.cmd("GET", f"cg:{k}")
                    else:
                        lc.cmd("SET", f"cg:{k}", payload_from_pool(pool, idx, 4096))
                    local_lats.append((time.monotonic() - s) * 1000.0)
            except Exception:
                local_err += 1
            finally:
                if lc is not None:
                    lc.close()
                with ops_lock:
                    lats.extend(local_lats)
                    errors[0] += local_err

        threads = [threading.Thread(target=worker, args=(i,)) for i in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        elapsed = max(0.001, time.monotonic() - probe_t0)
        stop_mon.set()
        mt.join(timeout=2.0)

        oom = max(peak_oom[0], read_cgroup_oom_kills(srv.java_pid()) if srv.proc is not None else 0)
        if not srv.alive() and srv.proc is not None and srv.proc.returncode in (-9, 137):
            oom = max(oom, 1)
        ops_per_sec = len(lats) / elapsed
        p99_ms = percentile(lats, 99.0)
        written_mib = (written * 4096) / (1024.0 * 1024.0)
        ok = (oom == 0) and (peak_rss[0] < 750.0) and (p99_ms < 15.0) and (ops_per_sec >= 3000.0) and (errors[0] == 0)
        detail = (f"written={written_mib:.0f}MiB oom={oom} peak_rss={peak_rss[0]:.0f}MiB "
                  f"ops={ops_per_sec:.0f}/s p99={p99_ms:.2f}ms err={errors[0]}")
        return ("PASS" if ok else "FAIL", detail)
    except Exception as e:
        stop_mon.set()
        oom = max(peak_oom[0], read_cgroup_oom_kills(srv.java_pid()) if srv.proc is not None else 0)
        if not srv.alive() and srv.proc is not None and srv.proc.returncode in (-9, 137):
            oom = max(oom, 1)
        return ("FAIL", f"oom={oom} peak_rss={peak_rss[0]:.0f}MiB err={e}")
    finally:
        stop_mon.set()
        srv.stop()


# ---------------- QUICK SUITE: HDD ----------------

def run_hdd_fsync_always_gc(jar, run_dir):
    port, mgmt = 17479, 19800
    srv = ServerProc("hdd-gc", jar, run_dir, port, mgmt,
                     mem_limit_bytes=32 * 1024 * 1024, xms="256m", xmx="512m",
                     fsync_policy="ALWAYS", wal_shards=4, wal_seg_bytes=8 * 1024 * 1024)
    try:
        srv.start()
        val = b"G" * 256
        duration = 8.0
        end_at = time.monotonic() + duration
        t0 = time.monotonic()
        lats = []
        errs = [0]
        lock = threading.Lock()

        def worker(tid):
            c = None
            local_lats = []
            local_errs = 0
            seq = 0
            try:
                c = RespClient("127.0.0.1", port, timeout=10.0)
                while time.monotonic() < end_at:
                    s = time.monotonic()
                    r = c.cmd_raw("SET", f"gc:{tid}:{seq}", val)
                    dt = (time.monotonic() - s) * 1000.0
                    if r == ("+", b"OK"):
                        local_lats.append(dt)
                    else:
                        local_errs += 1
                    seq += 1
            except Exception:
                local_errs += 1
            finally:
                if c is not None:
                    c.close()
                with lock:
                    lats.extend(local_lats)
                    errs[0] += local_errs

        threads = [threading.Thread(target=worker, args=(i,)) for i in range(16)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        elapsed = max(0.001, time.monotonic() - t0)
        ops_s = len(lats) / elapsed
        p50 = percentile(lats, 50.0)
        p99 = percentile(lats, 99.0)
        ok = (errs[0] == 0) and (ops_s >= 200.0)
        detail = f"ops={ops_s:.1f}/s p50={p50:.2f}ms p99={p99:.2f}ms err={errs[0]}"
        return ("PASS" if ok else "FAIL", detail)
    except Exception as e:
        return ("FAIL", str(e))
    finally:
        srv.stop()


def make_crash_val(pool, key, seq, total_len=4096):
    # Deterministic per (key, seq) 4 KiB value with embedded CRC32 of body
    body_len = total_len - 64
    off = (abs(hash((key, seq))) % max(1, len(pool) - body_len))
    body = pool[off:off + body_len]
    crc = zlib.crc32(body) & 0xFFFFFFFF
    hdr = f"CK|{key}|{seq}|{crc:08x}|".encode("ascii")
    pad = hdr + b"X" * max(0, 64 - len(hdr))
    return pad[:64] + body


def run_hdd_crash_kill9_recovery(jar, run_dir):
    port, mgmt = 17480, 19801
    data_dir = os.path.join(run_dir, "hdd-crash-data")
    srv = ServerProc("hdd-crash", jar, run_dir, port, mgmt,
                     mem_limit_bytes=4 * 1024 * 1024, xms="256m", xmx="512m",
                     fsync_policy="ALWAYS", wal_shards=4, wal_seg_bytes=4 * 1024 * 1024,
                     data_dir=data_dir)
    pool = make_incomp_pool(512 * 1024)
    expected = {}  # key -> None (deleted) or (seq, crc32_hex, full_crc32)
    try:
        srv.start()
        c = RespClient("127.0.0.1", port, timeout=15.0)
        # Phase 1: write 2000 x 4 KiB (~8 MiB)
        batch = []
        batch_meta = []
        for i in range(2000):
            k = f"ck:{i:04d}"
            v = make_crash_val(pool, k, 1, 4096)
            batch.append(("SET", k, v))
            batch_meta.append((k, 1, zlib.crc32(v) & 0xFFFFFFFF))
            if len(batch) == 32:
                res = c.pipeline_raw(batch)
                for (mk, ms, mc), r in zip(batch_meta, res):
                    assert r == ("+", b"OK"), f"write fail {mk}: {r}"
                    expected[mk] = (ms, mc)
                batch.clear()
                batch_meta.clear()
        if batch:
            res = c.pipeline_raw(batch)
            for (mk, ms, mc), r in zip(batch_meta, res):
                assert r == ("+", b"OK")
                expected[mk] = (ms, mc)
            batch.clear()
            batch_meta.clear()

        # Phase 2: overwrite 400 keys
        for i in range(400):
            k = f"ck:{i:04d}"
            v = make_crash_val(pool, k, 2, 4096)
            batch.append(("SET", k, v))
            batch_meta.append((k, 2, zlib.crc32(v) & 0xFFFFFFFF))
            if len(batch) == 32:
                res = c.pipeline_raw(batch)
                for (mk, ms, mc), r in zip(batch_meta, res):
                    assert r == ("+", b"OK")
                    expected[mk] = (ms, mc)
                batch.clear()
                batch_meta.clear()
        if batch:
            res = c.pipeline_raw(batch)
            for (mk, ms, mc), r in zip(batch_meta, res):
                assert r == ("+", b"OK")
                expected[mk] = (ms, mc)
            batch.clear()
            batch_meta.clear()

        # Phase 3: delete 400 keys
        for i in range(400, 800):
            k = f"ck:{i:04d}"
            batch.append(("DEL", k))
            batch_meta.append(k)
            if len(batch) == 32:
                res = c.pipeline_raw(batch)
                for mk, r in zip(batch_meta, res):
                    assert r == (":", 1), f"del fail {mk}: {r}"
                    expected[mk] = None
                batch.clear()
                batch_meta.clear()
        if batch:
            res = c.pipeline_raw(batch)
            for mk, r in zip(batch_meta, res):
                assert r == (":", 1)
                expected[mk] = None
            batch.clear()
            batch_meta.clear()

        sst_cnt = srv.wait_cold_sst(min_sst=1, timeout_sec=15.0)
        extra_i = 0
        while sst_cnt < 1 and extra_i < 1000:
            k = f"ck:pad:{extra_i:04d}"
            v = make_crash_val(pool, k, 1, 4096)
            assert c.cmd("SET", k, v) == b"OK"
            expected[k] = (1, zlib.crc32(v) & 0xFFFFFFFF)
            extra_i += 1
            if extra_i % 100 == 0:
                sst_cnt = srv.wait_cold_sst(min_sst=1, timeout_sec=2.0)
        sst_cnt = srv.wait_cold_sst(min_sst=1, timeout_sec=5.0)
        c.close()

        # Hard SIGKILL crash injection
        srv.kill9()
        time.sleep(0.5)

        # Restart on same data-dir
        srv2 = ServerProc("hdd-crash-post", jar, run_dir, port, mgmt,
                          mem_limit_bytes=4 * 1024 * 1024, xms="256m", xmx="512m",
                          fsync_policy="ALWAYS", wal_shards=4, wal_seg_bytes=4 * 1024 * 1024,
                          data_dir=data_dir)
        try:
            srv2.start(wait_sec=60.0)
            c2 = RespClient("127.0.0.1", port, timeout=15.0)
            missing = 0
            resurrected = 0
            corrupted = 0
            keys = sorted(expected.keys())
            for off in range(0, len(keys), 64):
                chunk = keys[off:off + 64]
                res = c2.pipeline_raw([("GET", k) for k in chunk])
                for k, (tag, val) in zip(chunk, res):
                    exp = expected[k]
                    if exp is None:
                        if val is not None:
                            resurrected += 1
                    else:
                        if tag != "$" or val is None:
                            missing += 1
                        else:
                            ms, mc = exp
                            if len(val) != 4096 or (zlib.crc32(val) & 0xFFFFFFFF) != mc:
                                corrupted += 1
                            elif not val.startswith(f"CK|{k}|{ms}|".encode("ascii")):
                                corrupted += 1
            c2.close()
            ok = (sst_cnt >= 1) and (missing == 0) and (resurrected == 0) and (corrupted == 0)
            detail = (f"keys={len(keys)} sst={sst_cnt} missing={missing} "
                      f"resurrected={resurrected} corrupted={corrupted}")
            return ("PASS" if ok else "FAIL", detail)
        finally:
            srv2.stop()
    except Exception as e:
        return ("FAIL", str(e))
    finally:
        srv.stop()


# ---------------- BENCH SUITE ----------------

def run_redis_benchmark_cmd(port, cmd_name, n, pipeline, clients=50, data_bytes=256):
    rb = shutil.which("redis-benchmark")
    if rb is not None:
        args = [rb, "-h", "127.0.0.1", "-p", str(port), "-c", str(clients),
                "-d", str(data_bytes), "-n", str(n), "-P", str(pipeline),
                "-t", cmd_name.lower(), "-q"]
        r = subprocess.run(args, capture_output=True, text=True, timeout=180)
        if r.returncode == 0:
            m = re.search(r"([0-9]+(?:\.[0-9]+)?)\s+requests per second", r.stdout)
            if m:
                return (float(m.group(1)), "redis-benchmark")
    # Pure Python fallback
    val = b"X" * data_bytes
    per_client = max(1, n // clients)
    done = [0]
    lock = threading.Lock()
    t0 = time.monotonic()

    def worker(tid):
        c = RespClient("127.0.0.1", port, timeout=15.0)
        cnt = 0
        try:
            while cnt < per_client:
                bsz = min(pipeline, per_client - cnt)
                cmds = []
                for j in range(bsz):
                    k = f"rb:{tid}:{(cnt + j) % 1000}"
                    cmds.append(("SET", k, val) if cmd_name.upper() == "SET" else ("GET", k))
                c.pipeline_raw(cmds)
                cnt += bsz
        finally:
            c.close()
            with lock:
                done[0] += cnt

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(clients)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    elapsed = max(0.001, time.monotonic() - t0)
    return (done[0] / elapsed, "py-fallback")


def bench_essd_all(jar, run_dir):
    rows = []
    # 1. Standard redis-benchmark (warm hot path)
    port, mgmt = 17379, 19700
    srv = ServerProc("bench-rb", jar, run_dir, port, mgmt,
                     mem_limit_bytes=256 * 1024 * 1024, xms="256m", xmx="512m",
                     gc_mode="zgc", extra_env={"MALLOC_ARENA_MAX": "2"})
    try:
        srv.start()
        for label, cmd_n, n_ops, pipe, base in (
            ("essd_rb_p1_set", "SET", 30000, 1, 26762.0),
            ("essd_rb_p1_get", "GET", 30000, 1, 59880.0),
            ("essd_rb_p16_set", "SET", 100000, 16, 175329.0),
            ("essd_rb_p16_get", "GET", 100000, 16, 686466.0),
        ):
            val, src = run_redis_benchmark_cmd(port, cmd_n, n_ops, pipe, clients=50, data_bytes=256)
            rows.append((label, f"ops/s ({src})", base, val))
    finally:
        srv.stop()

    pool = make_incomp_pool(8 * 1024 * 1024)

    # 2. 1C1G incompressible cold stress (~207 MiB cold, 30s)
    scope_1c = check_systemd_scope(cpu_quota="100%", mem_max="1G")
    port1, mgmt1 = 17383, 19704
    srv1 = ServerProc("bench-1c1g", jar, run_dir, port1, mgmt1,
                      mem_limit_bytes=128 * 1024 * 1024, xms="128m", xmx="512m",
                      gc_mode="g1", extra_env={"MALLOC_ARENA_MAX": "2"},
                      cgroup_prefix=scope_1c or [])
    try:
        srv1.start()
        c = RespClient("127.0.0.1", port1, timeout=15.0)
        n_keys = 100000
        batch = []
        for i in range(n_keys):
            batch.append(("SET", f"b1:{i}", payload_from_pool(pool, i, 2048)))
            if len(batch) == 250:
                c.pipeline_raw(batch)
                batch.clear()
        if batch:
            c.pipeline_raw(batch)
        c.close()

        lats = []
        lock = threading.Lock()
        end_at = time.monotonic() + 30.0
        t0 = time.monotonic()

        def w1(tid):
            lc = RespClient("127.0.0.1", port1, timeout=15.0)
            ll = []
            idx = tid * 1000003 + 7
            try:
                while time.monotonic() < end_at:
                    idx = (idx * 1664525 + 1013904223) & 0xFFFFFFFF
                    k = idx % n_keys
                    s = time.monotonic()
                    if (idx % 10) < 8:
                        lc.cmd("GET", f"b1:{k}")
                    else:
                        lc.cmd("SET", f"b1:{k}", payload_from_pool(pool, idx, 2048))
                    ll.append((time.monotonic() - s) * 1000.0)
            finally:
                lc.close()
                with lock:
                    lats.extend(ll)

        ts = [threading.Thread(target=w1, args=(i,)) for i in range(12)]
        for t in ts:
            t.start()
        for t in ts:
            t.join()
        elapsed = max(0.001, time.monotonic() - t0)
        rss = read_rss_mib(srv1.java_pid())
        ops = len(lats) / elapsed
        p99 = percentile(lats, 99.0)
        tag = "cgroup" if scope_1c else "no-cgroup"
        rows.append(("essd_1c1g_cold_stress", f"ops/s ({tag})", 3326.0, ops))
        rows.append(("essd_1c1g_cold_stress", f"RSS MiB ({tag})", 559.0, rss))
        rows.append(("essd_1c1g_cold_stress", f"P99 ms ({tag})", 36.3, p99))
    finally:
        srv1.stop()

    # 3. 2C2G 300 MiB incompressible 90/10 hot + scan pollution (30s)
    scope_2c = check_systemd_scope(cpu_quota="200%", mem_max="2G")
    port2, mgmt2 = 17384, 19705
    srv2 = ServerProc("bench-2c2g", jar, run_dir, port2, mgmt2,
                      mem_limit_bytes=128 * 1024 * 1024, xms="128m", xmx="512m",
                      gc_mode="g1", extra_env={"MALLOC_ARENA_MAX": "2"},
                      cgroup_prefix=scope_2c or [])
    try:
        srv2.start()
        c = RespClient("127.0.0.1", port2, timeout=15.0)
        n_keys = 150000
        hot_keys = 15000
        batch = []
        for i in range(n_keys):
            batch.append(("SET", f"b2:{i}", payload_from_pool(pool, i, 2048)))
            if len(batch) == 250:
                c.pipeline_raw(batch)
                batch.clear()
        if batch:
            c.pipeline_raw(batch)
        c.close()

        lats = []
        lock = threading.Lock()
        stop_scan = threading.Event()
        end_at = time.monotonic() + 30.0
        t0 = time.monotonic()

        def biz(tid):
            lc = RespClient("127.0.0.1", port2, timeout=15.0)
            ll = []
            idx = tid * 2000003 + 11
            try:
                while time.monotonic() < end_at:
                    idx = (idx * 1664525 + 1013904223) & 0xFFFFFFFF
                    if (idx % 10) < 9:
                        k = idx % hot_keys
                    else:
                        k = hot_keys + (idx % (n_keys - hot_keys))
                    s = time.monotonic()
                    if ((idx >> 8) % 10) < 8:
                        lc.cmd("GET", f"b2:{k}")
                    else:
                        lc.cmd("SET", f"b2:{k}", payload_from_pool(pool, idx, 2048))
                    ll.append((time.monotonic() - s) * 1000.0)
            finally:
                lc.close()
                with lock:
                    lats.extend(ll)

        def scanner(tid):
            lc = RespClient("127.0.0.1", port2, timeout=15.0)
            pos = hot_keys + tid * 10000
            try:
                while not stop_scan.is_set() and time.monotonic() < end_at:
                    lc.cmd("GET", f"b2:{pos}")
                    pos += 1
                    if pos >= n_keys:
                        pos = hot_keys
            finally:
                lc.close()

        b_ts = [threading.Thread(target=biz, args=(i,)) for i in range(12)]
        s_ts = [threading.Thread(target=scanner, args=(i,)) for i in range(4)]
        for t in s_ts + b_ts:
            t.start()
        for t in b_ts:
            t.join()
        stop_scan.set()
        for t in s_ts:
            t.join()
        elapsed = max(0.001, time.monotonic() - t0)
        rss = read_rss_mib(srv2.java_pid())
        ops = len(lats) / elapsed
        p99 = percentile(lats, 99.0)
        tag = "cgroup" if scope_2c else "no-cgroup"
        rows.append(("essd_2c2g_90_10_scan", f"ops/s ({tag})", 4007.0, ops))
        rows.append(("essd_2c2g_90_10_scan", f"P99 ms ({tag})", 10.02, p99))
        rows.append(("essd_2c2g_90_10_scan", f"RSS MiB ({tag})", 592.0, rss))
    finally:
        srv2.stop()

    return rows


def bench_hdd_all(jar, run_dir):
    port, mgmt = 17481, 19802
    srv = ServerProc("bench-hdd", jar, run_dir, port, mgmt,
                     mem_limit_bytes=64 * 1024 * 1024, xms="256m", xmx="512m",
                     fsync_policy="ALWAYS", wal_shards=4, wal_seg_bytes=8 * 1024 * 1024)
    try:
        srv.start()
        val, src = run_redis_benchmark_cmd(port, "SET", 3000, 1, clients=50, data_bytes=256)
        return [("hdd_fsync_always_c50", f"ops/s ({src})", 4335.0, val)]
    finally:
        srv.stop()


def main():
    role = sys.argv[1]
    mode = sys.argv[2]
    run_dir = sys.argv[3]
    jar = os.path.join(run_dir, "tiering-server.jar")

    if mode == "quick":
        results = []
        if role == "ESSD":
            shared = ServerProc("essd-shared", jar, run_dir, 17379, 19700,
                                mem_limit_bytes=64 * 1024 * 1024, xms="256m", xmx="512m")
            try:
                shared.start()
                st, dt = run_essd_health_basic(17379, 19700)
                results.append({"name": "essd_health_basic", "req": "always", "status": st, "detail": dt})
                st, dt = run_essd_client_compat(17379)
                results.append({"name": "essd_client_compat", "req": "batch2", "status": st, "detail": dt})
                st, dt = run_essd_security_poc(17379)
                results.append({"name": "essd_security_poc", "req": "batch2", "status": st, "detail": dt})
            except Exception as e:
                results.append({"name": "essd_health_basic", "req": "always", "status": "FAIL", "detail": str(e)})
            finally:
                shared.stop()

            st, dt = run_essd_slow_consumer_guard(jar, run_dir)
            results.append({"name": "essd_slow_consumer_guard", "req": "batch2", "status": st, "detail": dt})

            st, dt = run_essd_cold_redteam_21(jar, run_dir)
            results.append({"name": "essd_cold_redteam_21", "req": "always", "status": st, "detail": dt})

            st, dt = run_essd_tmpfs_enospc(jar, run_dir)
            results.append({"name": "essd_tmpfs_enospc", "req": "batch2", "status": st, "detail": dt})

            st, dt = run_essd_1c1g_short_limit(jar, run_dir)
            results.append({"name": "essd_1c1g_short_limit", "req": "stage3", "status": st, "detail": dt})

        elif role == "HDD":
            st, dt = run_hdd_fsync_always_gc(jar, run_dir)
            results.append({"name": "hdd_fsync_always_gc", "req": "always", "status": st, "detail": dt})

            st, dt = run_hdd_crash_kill9_recovery(jar, run_dir)
            results.append({"name": "hdd_crash_kill9_recovery", "req": "always", "status": st, "detail": dt})

        print(json.dumps({"role": role, "mode": mode, "results": results}))
    elif mode == "bench":
        rows = bench_essd_all(jar, run_dir) if role == "ESSD" else bench_hdd_all(jar, run_dir)
        print(json.dumps({"role": role, "mode": mode, "rows": rows}))
    else:
        raise SystemExit(f"unknown mode: {mode}")


if __name__ == "__main__":
    main()
PY_EOF

echo "cloud-gate: mode=${MODE} stage=${STAGE} revision=${REVISION} run_id=${RUN_ID}"
echo "cloud-gate: probing SSH connectivity for roles ESSD and HDD..."
detect_ssh_for_role "ESSD" "$ESSD_HOST"
detect_ssh_for_role "HDD" "$HDD_HOST"

prepare_role() {
    local role="$1"
    local q_run_dir
    printf -v q_run_dir '%q' "$REMOTE_RUN_DIR"
    ssh_role "$role" "mkdir -p -- ${q_run_dir} && command -v python3 >/dev/null && java -version >/dev/null 2>&1"
    scp_to_role "$role" "$JAR_PATH" "${REMOTE_RUN_DIR}/tiering-server.jar"
    scp_to_role "$role" "$RUNNER_PY" "${REMOTE_RUN_DIR}/gate_runner.py"
}

echo "cloud-gate: uploading JAR and stdlib runner to isolated remote dirs..."
ESSD_TOUCHED=1
HDD_TOUCHED=1
prepare_role "ESSD" &
PREP_ESSD_PID=$!
prepare_role "HDD" &
PREP_HDD_PID=$!
PREP_RC=0
wait "$PREP_ESSD_PID" || { echo "cloud-gate: ERROR failed preparing role ESSD." >&2; PREP_RC=1; }
wait "$PREP_HDD_PID" || { echo "cloud-gate: ERROR failed preparing role HDD." >&2; PREP_RC=1; }
if (( PREP_RC != 0 )); then
    exit 1
fi

ESSD_OUT="$LOCAL_TMPDIR/essd.json"
HDD_OUT="$LOCAL_TMPDIR/hdd.json"
ESSD_ERR="$LOCAL_TMPDIR/essd.err"
HDD_ERR="$LOCAL_TMPDIR/hdd.err"

echo "cloud-gate: running ${MODE} suites in parallel on ESSD and HDD..."
T_START="$(date +%s)"
printf -v Q_REMOTE_RUN_DIR '%q' "$REMOTE_RUN_DIR"
printf -v Q_REMOTE_RUNNER '%q' "${REMOTE_RUN_DIR}/gate_runner.py"
printf -v Q_MODE '%q' "$MODE"
ssh_role "ESSD" "python3 ${Q_REMOTE_RUNNER} ESSD ${Q_MODE} ${Q_REMOTE_RUN_DIR}" >"$ESSD_OUT" 2>"$ESSD_ERR" &
PID_ESSD=$!
ssh_role "HDD" "python3 ${Q_REMOTE_RUNNER} HDD ${Q_MODE} ${Q_REMOTE_RUN_DIR}" >"$HDD_OUT" 2>"$HDD_ERR" &
PID_HDD=$!

RC_ESSD=0
RC_HDD=0
wait "$PID_ESSD" || RC_ESSD=$?
wait "$PID_HDD" || RC_HDD=$?
T_END="$(date +%s)"
WALL_SEC=$(( T_END - T_START ))

if (( RC_ESSD != 0 )); then
    echo "cloud-gate: ERROR remote runner failed on role ESSD (rc=${RC_ESSD})" >&2
    sed -n '1,20p' "$ESSD_ERR" >&2 || true
fi
if (( RC_HDD != 0 )); then
    echo "cloud-gate: ERROR remote runner failed on role HDD (rc=${RC_HDD})" >&2
    sed -n '1,20p' "$HDD_ERR" >&2 || true
fi
if (( RC_ESSD != 0 || RC_HDD != 0 )); then
    exit 1
fi

# Evaluate results with local python3 (or python fallback on Windows)
PY_LOCAL=""
if command -v python3 >/dev/null 2>&1; then
    PY_LOCAL="python3"
elif command -v python >/dev/null 2>&1; then
    PY_LOCAL="python"
else
    echo "cloud-gate: ERROR local python3/python required to format report." >&2
    exit 2
fi

"$PY_LOCAL" - "$MODE" "$STAGE" "$WALL_SEC" "$ESSD_OUT" "$HDD_OUT" <<'REPORT_EOF'
import json
import sys

mode, stage, wall_sec, essd_path, hdd_path = sys.argv[1:6]
essd = json.load(open(essd_path, "r", encoding="utf-8"))
hdd = json.load(open(hdd_path, "r", encoding="utf-8"))

stage_rank = {
    "baseline": 0,
    "batch1": 1,
    "batch2": 2,
    "stage3": 3,
    "strict": 4,
}
req_rank = {
    "always": 0,
    "batch2": 2,
    "stage3": 3,
}

if mode == "quick":
    all_res = essd.get("results", []) + hdd.get("results", [])
    n_pass = n_exp_red = n_fail = n_skip = 0
    print(f"\n=== Tiering-KV Dual-Cloud Gate Summary (stage={stage}, wall={wall_sec}s) ===")
    print(f"{'Check':<26} {'Req':<8} {'Outcome':<14} Details")
    print("-" * 96)
    for r in all_res:
        name = r["name"]
        req = r["req"]
        raw = r["status"]
        detail = r["detail"]
        if raw.startswith("SKIP"):
            if stage == "strict":
                outcome = "FAIL(strict-skip)"
                n_fail += 1
            else:
                outcome = raw
                n_skip += 1
        elif raw == "PASS":
            outcome = "PASS"
            n_pass += 1
        else:
            if stage_rank[stage] < req_rank.get(req, 0):
                outcome = "EXPECTED-RED"
                n_exp_red += 1
            else:
                outcome = "FAIL"
                n_fail += 1
        print(f"{name:<26} {req:<8} {outcome:<14} {detail}")
    print("-" * 96)
    print(f"Totals: PASS={n_pass} EXPECTED-RED={n_exp_red} FAIL={n_fail} SKIP={n_skip}")
    sys.exit(1 if n_fail > 0 else 0)
else:
    import os
    rows = essd.get("rows", []) + hdd.get("rows", [])
    print(f"\n=== Tiering-KV Dual-Cloud Benchmark vs v7.2.1 Baseline (wall={wall_sec}s) ===")
    print(f"{'Scenario':<24} | {'Metric':<18} | {'v7.2.1 Baseline':>15} | {'Current':>12} | {'Delta':>10}")
    print("-" * 91)
    regressions = []
    for scen, metric, base, cur in rows:
        delta_pct = ((cur - base) / base * 100.0) if base else 0.0
        print(f"{scen:<24} | {metric:<18} | {base:>15.2f} | {cur:>12.2f} | {delta_pct:>+9.1f}%")
        if base and ("ops" in metric.lower() or "qps" in metric.lower()) and delta_pct < -10.0:
            regressions.append(f"{scen}/{metric}: {delta_pct:+.1f}%")
        if base and ("p99" in metric.lower() or "rss" in metric.lower()) and delta_pct > 15.0:
            regressions.append(f"{scen}/{metric}: {delta_pct:+.1f}%")
    print("-" * 91)
    if regressions and os.environ.get("TIERING_CLOUD_BENCH_ALLOW_REGRESSION", "0") != "1":
        print(f"BENCHMARK REGRESSION DETECTED: {', '.join(regressions)}", file=sys.stderr)
        sys.exit(1)
    sys.exit(0)
REPORT_EOF
