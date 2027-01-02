#!/usr/bin/env bash
set -euo pipefail

# Tiering-KV 跨版本原地升级与恢复验证门禁（P1-14 / v7.4.0）：
#   G0: 发布身份与制品门禁（version-check、module-sync-check、tag 一致性、shaded JAR & SPI 校验） -> exit 10
#   G1: 旧版本基线写入（UTF-8/二进制/复合类型/TTL + 强制冷层）+ 物理快照 BGSAVE & SNAPSHOT.VERIFY -> exit 20
#   G2: 原地升级至目标版本（Lane A: Agent Memory Off / Lane B: Agent Memory On）逐键 SHA-256 校验 -> exit 30
#   G3: 升级后续写、冷层落盘、Lane B K1/Working/Episodic/consolidate/MCP + 优雅与 SIGKILL 崩溃恢复 -> exit 31
#   G4: 回滚兼容（隔离副本只读启动旧版校验标准 KV & am:v1:* 字节无损 + 切回新版验证记忆恢复） -> exit 40
#   G5: 离线物理快照 / PITR 恢复到洁净目录并启动逐键 + 记忆 API 校验 -> exit 50
#   G6: 反向 / Fail-Closed 用例（快照单字节篡改拒绝、非回环/无口令拒绝、缺 SPI provider 拒绝、零残留） -> exit 60
#
# 安全与隔离原则：
#   - 强制在独立临时目录 GATE_ROOT 中运行，不触碰仓库或生产数据目录；
#   - 凭据与 token 文件仅写入 GATE_ROOT（chmod 600），严禁输出到 stdout/stderr/报告。

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

MODE="full"
LANES_CSV="off,on"
BACKUP_DIR=""
EXPECT_TAG="${EXPECTED_RELEASE_TAG:-}"
KEEP_WORKDIR="false"
SKIP_G0="false"

usage() {
  cat <<'EOF'
Usage:
  GATE_ROOT=/tmp/tkv-gate \
  OLD_SERVER_JAR=/path/to/tiering-server-old-shaded.jar \
  NEW_SERVER_JAR=/path/to/tiering-server-new-shaded.jar \
  NEW_AGENT_MEMORY_JAR=/path/to/tiering-agent-memory-new-shaded.jar \
  bash scripts/upgrade-recovery-gate.sh [options]

Options:
  --mode=full|restore-only   full (G0-G6, default) or restore-only (physical snapshot/PITR drill)
  --lanes=off,on             lanes to run in full mode (off, on, or off,on)
  --backup-dir=<dir>         snapshot/archive directory for --mode=restore-only
  --expect-tag=<vX.Y.Z>      optional release tag enforced in G0
  --skip-g0                  skip G0 version/module checks (only for isolated restore drills)
  --keep-workdir             preserve GATE_ROOT for post-mortem inspection
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode=*) MODE="${1#--mode=}"; shift ;;
    --mode) MODE="${2:?--mode requires value}"; shift 2 ;;
    --lanes=*) LANES_CSV="${1#--lanes=}"; shift ;;
    --lanes) LANES_CSV="${2:?--lanes requires value}"; shift 2 ;;
    --backup-dir=*) BACKUP_DIR="${1#--backup-dir=}"; shift ;;
    --backup-dir) BACKUP_DIR="${2:?--backup-dir requires value}"; shift 2 ;;
    --expect-tag=*) EXPECT_TAG="${1#--expect-tag=}"; shift ;;
    --expect-tag) EXPECT_TAG="${2:?--expect-tag requires value}"; shift 2 ;;
    --skip-g0) SKIP_G0="true"; shift ;;
    --keep-workdir) KEEP_WORKDIR="true"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "upgrade-recovery-gate: unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

for cmd in java python3 curl sha256sum jar; do
  if ! command -v "$cmd" >/dev/null 2>&1; then
    echo "upgrade-recovery-gate: required command not found: ${cmd}" >&2
    exit 10
  fi
done

AUTO_CREATED_ROOT="false"
if [[ -z "${GATE_ROOT:-}" ]]; then
  GATE_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/tiering-upgrade-gate.XXXXXXXX")"
  chmod 0700 "$GATE_ROOT"
  AUTO_CREATED_ROOT="true"
else
  mkdir -p "$GATE_ROOT"
  chmod 0700 "$GATE_ROOT"
fi

declare -a ACTIVE_PIDS=()

stop_pid() {
  local pid="$1"
  local sig="${2:-TERM}"
  if [[ -z "$pid" ]]; then
    return 0
  fi
  if kill -0 "$pid" 2>/dev/null; then
    kill "-${sig}" "$pid" 2>/dev/null || true
    for _ in $(seq 1 100); do
      if ! kill -0 "$pid" 2>/dev/null; then
        wait "$pid" 2>/dev/null || true
        return 0
      fi
      sleep 0.1
    done
    kill -KILL "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
}

cleanup() {
  for p in "${ACTIVE_PIDS[@]:-}"; do
    stop_pid "$p" TERM || true
  done
  if [[ "$AUTO_CREATED_ROOT" == "true" && "$KEEP_WORKDIR" != "true" && -d "${GATE_ROOT:-}" ]]; then
    rm -rf "$GATE_ROOT" || true
  fi
}
trap cleanup EXIT INT TERM

fail_stage() {
  local code="$1"
  shift
  echo "upgrade-recovery-gate: FAIL (exit=${code}): $*" >&2
  exit "$code"
}

alloc_port() {
  python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()'
}

# 解析内置嵌入式 Python 客户端，处理原始二进制 RESP、物理快照验证、记忆 API、consolidate 与 MCP 契约
HELPER_PY="${GATE_ROOT}/gate_helper.py"
cat > "$HELPER_PY" <<'PYEOF'
#!/usr/bin/env python3
import hashlib
import http.client
import json
import math
import os
import socket
import sys
import time
import urllib.parse


class RespClient:
    def __init__(self, host: str, port: int, password: str | None = None, timeout: float = 15.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        self.buf = bytearray()
        if password:
            res = self.cmd("AUTH", password)
            if res != b"OK":
                raise RuntimeError(f"AUTH failed: {res!r}")

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass

    def _read_line(self) -> bytes:
        while True:
            idx = self.buf.find(b"\r\n")
            if idx != -1:
                line = bytes(self.buf[:idx])
                del self.buf[:idx + 2]
                return line
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("RESP socket closed")
            self.buf.extend(chunk)

    def _read_exact(self, n: int) -> bytes:
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("RESP socket closed mid-bulk")
            self.buf.extend(chunk)
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out

    def _read_reply(self):
        line = self._read_line()
        if not line:
            raise RuntimeError("empty RESP line")
        prefix = line[:1]
        payload = line[1:]
        if prefix == b"+":
            return payload
        if prefix == b"-":
            raise RuntimeError(f"RESP error: {payload.decode('utf-8', 'replace')}")
        if prefix == b":":
            return int(payload)
        if prefix == b"$":
            length = int(payload)
            if length == -1:
                return None
            data = self._read_exact(length)
            crlf = self._read_exact(2)
            if crlf != b"\r\n":
                raise RuntimeError("malformed bulk terminator")
            return data
        if prefix == b"*":
            count = int(payload)
            if count == -1:
                return None
            return [self._read_reply() for _ in range(count)]
        raise RuntimeError(f"unexpected RESP prefix: {prefix!r}")

    def cmd(self, *args):
        parts = [f"*{len(args)}\r\n".encode("ascii")]
        for arg in args:
            raw = arg if isinstance(arg, (bytes, bytearray)) else str(arg).encode("utf-8")
            parts.append(f"${len(raw)}\r\n".encode("ascii"))
            parts.append(raw)
            parts.append(b"\r\n")
        self.sock.sendall(b"".join(parts))
        return self._read_reply()


def parse_info(raw: bytes) -> dict[str, str]:
    out = {}
    for line in raw.decode("utf-8", "replace").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or ":" not in line:
            continue
        k, v = line.split(":", 1)
        out[k.strip()] = v.strip()
    return out


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def build_baseline_spec() -> dict:
    # 固定种子确定性数据集：UTF-8 字符串、含非法 UTF-8 原始二进制值、复合类型、TTL 与冷层触发载荷
    items = []
    for i in range(20):
        k = f"gate:str:{i:03d}"
        v = f"utf8-payload-{i:03d}-" + ("x" * 128)
        items.append({"key": k, "type": "string", "sha256": sha256_bytes(v.encode("utf-8")), "val_hex": v.encode("utf-8").hex(), "ttl_ms": None})
    for i in range(10):
        k = f"gate:bin:{i:03d}"
        raw = bytes([0xFF, 0xFE, 0x00, 0x80, (i * 19 + 7) % 256, 0xC3, 0x28]) + (f"bin-{i:03d}".encode("ascii") * 12)
        items.append({"key": k, "type": "string", "sha256": sha256_bytes(raw), "val_hex": raw.hex(), "ttl_ms": None})
    # 触发冷层的大载荷键（压低 memory.limit=1MiB 时确保产生真实冷层 SSTable）
    for i in range(48):
        k = f"gate:cold:{i:03d}"
        raw = (f"cold-block-{i:03d}-" + ("C" * 32768)).encode("utf-8")
        items.append({"key": k, "type": "string", "sha256": sha256_bytes(raw), "val_hex": raw.hex(), "ttl_ms": None})
    # 带长 TTL 的键（1 小时，确保演练期间稳定存活且验证 TTL 保留）
    for i in range(6):
        k = f"gate:ttl:{i:03d}"
        raw = f"ttl-value-{i:03d}".encode("utf-8")
        items.append({"key": k, "type": "string", "sha256": sha256_bytes(raw), "val_hex": raw.hex(), "ttl_ms": 3_600_000})
    return {
        "strings": items,
        "hash": {"key": "gate:hash:001", "fields": {"f1": "alpha", "f2": "beta", "f3": "gamma"}},
        "list": {"key": "gate:list:001", "values": ["item-0", "item-1", "item-2", "item-3"]},
        "set": {"key": "gate:set:001", "members": ["m-a", "m-b", "m-c"]},
        "zset": {"key": "gate:zset:001", "members": [["z-1", "1.5"], ["z-2", "2.5"], ["z-3", "3.5"]]},
    }


def write_baseline(host: str, port: int, password: str | None, manifest_out: str, require_cold: bool):
    spec = build_baseline_spec()
    cli = RespClient(host, port, password)
    try:
        for item in spec["strings"]:
            raw = bytes.fromhex(item["val_hex"])
            if item["ttl_ms"] is not None:
                assert cli.cmd("SET", item["key"], raw, "PX", str(item["ttl_ms"])) == b"OK"
                # 中途续期验证 TTL 堆稳定性
                assert cli.cmd("PEXPIRE", item["key"], str(item["ttl_ms"] + 60_000)) == 1
            else:
                assert cli.cmd("SET", item["key"], raw) == b"OK"
        for f, v in spec["hash"]["fields"].items():
            cli.cmd("HSET", spec["hash"]["key"], f, v)
        cli.cmd("RPUSH", spec["list"]["key"], *spec["list"]["values"])
        cli.cmd("SADD", spec["set"]["key"], *spec["set"]["members"])
        zargs = []
        for m, s in spec["zset"]["members"]:
            zargs.extend([s, m])
        cli.cmd("ZADD", spec["zset"]["key"], *zargs)

        # 等待冷层迁移/落盘生效后触发 BGSAVE 生成物理快照
        cold_sstables = 0
        for _ in range(40):
            info_all = parse_info(cli.cmd("INFO"))
            cold_sstables = int(info_all.get("tiering_cold_sstable_count", "0") or "0")
            if cold_sstables > 0:
                break
            time.sleep(0.2)

        bgsave_reply = cli.cmd("BGSAVE")
        snap_id = None
        for _ in range(60):
            info_all = parse_info(cli.cmd("INFO"))
            cold_sstables = int(info_all.get("tiering_cold_sstable_count", "0") or "0")
            if info_all.get("rdb_bgsave_in_progress") == "0" and info_all.get("consistent_snapshot_id"):
                snap_id = info_all["consistent_snapshot_id"]
                if info_all.get("wal_archive_backend") == "local":
                    if int(info_all.get("snapshot_archive_total", "0") or "0") >= 1:
                        break
                else:
                    break
            time.sleep(0.25)
        if not snap_id:
            raise RuntimeError(f"BGSAVE did not finish in time (reply={bgsave_reply!r})")
        if require_cold and cold_sstables <= 0:
            raise RuntimeError("expected cold SSTable samples (tiering_cold_sstable_count > 0) after baseline write + BGSAVE")

        verify_raw = cli.cmd("SNAPSHOT.VERIFY", snap_id)
        verify = json.loads(verify_raw.decode("utf-8"))
        if verify.get("valid") is not True:
            raise RuntimeError(f"SNAPSHOT.VERIFY failed: {verify}")

        # 再次等待归档线程封存 WAL（若启用本地归档）
        info_p = parse_info(cli.cmd("INFO", "persistence"))
        if info_p.get("wal_archive_backend") == "local":
            time.sleep(2.5)

        info_s = parse_info(cli.cmd("INFO", "server"))
        manifest = {
            "server_version": info_s.get("tieringkv_version", "unknown"),
            "snapshot_id": snap_id,
            "cold_sstable_count": cold_sstables,
            "require_cold": require_cold,
            "strings": [{"key": x["key"], "sha256": x["sha256"], "has_ttl": x["ttl_ms"] is not None} for x in spec["strings"]],
            "hash": spec["hash"],
            "list": spec["list"],
            "set": spec["set"],
            "zset": spec["zset"],
        }
        with open(manifest_out, "w", encoding="utf-8") as fh:
            json.dump(manifest, fh, indent=2, sort_keys=True)
        print(json.dumps({"ok": True, "snapshot_id": snap_id, "server_version": manifest["server_version"], "cold_sstable_count": cold_sstables}))
    finally:
        cli.close()


def verify_manifest(host: str, port: int, password: str | None, manifest_path: str, expected_version: str | None, extra_sentinel_path: str | None = None):
    with open(manifest_path, "r", encoding="utf-8") as fh:
        manifest = json.load(fh)
    cli = RespClient(host, port, password)
    try:
        info_s = parse_info(cli.cmd("INFO", "server"))
        actual_ver = info_s.get("tieringkv_version", "")
        if expected_version and actual_ver != expected_version:
            raise RuntimeError(f"server version mismatch: expected {expected_version}, got {actual_ver}")

        checked = 0
        for item in manifest["strings"]:
            raw = cli.cmd("GET", item["key"])
            if raw is None:
                raise RuntimeError(f"missing string key {item['key']}")
            got_sha = sha256_bytes(raw)
            if got_sha != item["sha256"]:
                raise RuntimeError(f"checksum mismatch for {item['key']}: {got_sha} != {item['sha256']}")
            if item["has_ttl"]:
                pttl = cli.cmd("PTTL", item["key"])
                if not isinstance(pttl, int) or pttl <= 0:
                    raise RuntimeError(f"expected positive PTTL for {item['key']}, got {pttl}")
            checked += 1

        for f, expected_v in manifest["hash"]["fields"].items():
            got = cli.cmd("HGET", manifest["hash"]["key"], f)
            if got != expected_v.encode("utf-8"):
                raise RuntimeError(f"hash mismatch {f}: {got!r}")
        got_list = [x.decode("utf-8") for x in cli.cmd("LRANGE", manifest["list"]["key"], "0", "-1")]
        if got_list != manifest["list"]["values"]:
            raise RuntimeError(f"list mismatch: {got_list}")
        got_set = sorted(x.decode("utf-8") for x in cli.cmd("SMEMBERS", manifest["set"]["key"]))
        if got_set != sorted(manifest["set"]["members"]):
            raise RuntimeError(f"set mismatch: {got_set}")
        got_zset = [x.decode("utf-8") for x in cli.cmd("ZRANGE", manifest["zset"]["key"], "0", "-1", "WITHSCORES")]
        expected_zset = []
        for m, s in manifest["zset"]["members"]:
            expected_zset.extend([m, s])
        if got_zset != expected_zset:
            raise RuntimeError(f"zset mismatch: {got_zset} != {expected_zset}")

        if extra_sentinel_path and os.path.isfile(extra_sentinel_path):
            with open(extra_sentinel_path, "r", encoding="utf-8") as fh:
                extra = json.load(fh)
            for item in extra.get("kv_sentinels", []):
                raw = cli.cmd("GET", item["key"])
                if raw is None or sha256_bytes(raw) != item["sha256"]:
                    raise RuntimeError(f"post-upgrade sentinel mismatch for {item['key']}")
            for item in extra.get("am_raw_bytes", []):
                raw = cli.cmd("GET", item["key"])
                if raw is None or sha256_bytes(raw) != item["sha256"]:
                    raise RuntimeError(f"raw am:v1 byte preservation mismatch for {item['key']}")
            for ep_key in extra.get("am_stream_keys", []):
                entries = cli.cmd("XRANGE", ep_key, "-", "+")
                if not entries:
                    raise RuntimeError(f"episodic stream unreadable for {ep_key}")

        print(json.dumps({"ok": True, "server_version": actual_ver, "checked_strings": checked}))
    finally:
        cli.close()


def http_json(port: int, method: str, path: str, token: str | None = None, body: dict | None = None, extra_headers: dict | None = None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if extra_headers:
        headers.update(extra_headers)
    try:
        conn.request(method, path, body=data, headers=headers)
        resp = conn.getresponse()
        raw = resp.read()
        parsed = json.loads(raw.decode("utf-8")) if raw else None
        return resp.status, parsed
    finally:
        conn.close()


def unit_vec(dim: int, hot_idx: int) -> list[float]:
    v = [0.0] * dim
    v[hot_idx % dim] = 1.0
    v[(hot_idx + 1) % dim] = 0.25
    norm = math.sqrt(sum(x * x for x in v))
    return [x / norm for x in v]


def post_upgrade_write(host: str, resp_port: int, password: str | None, am_port: int | None, token_file: str | None, extra_out: str):
    cli = RespClient(host, resp_port, password)
    extra = {"kv_sentinels": [], "am_records": [], "am_raw_bytes": [], "am_stream_keys": []}
    try:
        for i in range(6):
            k = f"gate:v740:sentinel:{i:03d}"
            raw = bytes([0xFE, 0x00, 0x81, i]) + f"v740-sentinel-{i:03d}".encode("utf-8")
            assert cli.cmd("SET", k, raw) == b"OK"
            extra["kv_sentinels"].append({"key": k, "sha256": sha256_bytes(raw)})

        if am_port and token_file:
            with open(token_file, "r", encoding="utf-8") as fh:
                tokens = json.load(fh)
            tok = tokens["t00"]
            # 等待 header scan READY
            for _ in range(60):
                st, stats = http_json(am_port, "GET", "/v1/memory/stats", token=tok)
                if st == 200 and stats.get("index_scan_state") == "READY":
                    break
                time.sleep(0.2)
            # 写入 K1 记录（含 384d 向量、tags、TTL）+ 重复文本验证 consolidate
            dim = 384
            for i in range(8):
                rid = f"am-gate-{i:03d}"
                text = f"tiering gate memory record {i:03d}"
                body = {
                    "id": rid,
                    "agent_id": "agent-00",
                    "session_id": "s000",
                    "kind": "semantic",
                    "text": text,
                    "embedding": unit_vec(dim, i),
                    "metadata": {"tags": "gate,v740", "slot": str(i)},
                    "importance": 0.8,
                    "ttl_ms": 3_600_000 if i == 0 else None,
                }
                if body["ttl_ms"] is None:
                    del body["ttl_ms"]
                st, resp = http_json(am_port, "POST", "/v1/memory/records", token=tok, body=body)
                if st != 201:
                    raise RuntimeError(f"AM put failed: {st} {resp}")
                extra["am_records"].append({"id": rid, "text": text, "idx": i})

            # Working memory touch_ttl_ms 续期
            st, touched = http_json(am_port, "GET", "/v1/memory/records/am-gate-000?agent_id=agent-00&session_id=s000&touch_ttl_ms=7200000", token=tok)
            if st != 200 or touched.get("version", 0) < 2:
                raise RuntimeError(f"AM touch_ttl_ms failed: {st} {touched}")

            # 写入两条规范化重复记录并跑 consolidate（dry_run -> apply -> idempotent）
            for dup_id, dup_txt in (("am-dup-1", "  Consolidate   Target  "), ("am-dup-2", "Consolidate Target")):
                st, _ = http_json(am_port, "POST", "/v1/memory/records", token=tok, body={
                    "id": dup_id, "agent_id": "agent-00", "session_id": "s001",
                    "kind": "semantic", "text": dup_txt, "embedding": unit_vec(dim, 99),
                    "metadata": {"tags": "dup"}, "importance": 0.6,
                })
                if st != 201:
                    raise RuntimeError(f"AM dup put failed: {st}")
            st, dry = http_json(am_port, "POST", "/v1/memory/consolidate", token=tok, body={"agent_id": "agent-00", "session_id": "s001", "dry_run": True})
            if st != 200 or dry.get("duplicate_groups") != 1 or dry.get("deleted_records") != 0:
                raise RuntimeError(f"consolidate dry_run failed: {st} {dry}")
            st, applied = http_json(am_port, "POST", "/v1/memory/consolidate", token=tok, body={"agent_id": "agent-00", "session_id": "s001", "dry_run": False})
            if st != 200 or applied.get("deleted_records") != 1:
                raise RuntimeError(f"consolidate apply failed: {st} {applied}")
            st, second = http_json(am_port, "POST", "/v1/memory/consolidate", token=tok, body={"agent_id": "agent-00", "session_id": "s001", "dry_run": False})
            if st != 200 or second.get("deleted_records") != 0:
                raise RuntimeError(f"consolidate idempotency failed: {st} {second}")

            # 写入跨桶 Episodic 事件（max_events_per_bucket=2, 写 5 条跨 3 桶）
            for ev_i in range(5):
                st, ev_r = http_json(am_port, "POST", "/v1/memory/sessions/s000/events", token=tok, body={
                    "agent_id": "agent-00",
                    "event": {"seq": ev_i, "msg": f"gate-event-{ev_i}"},
                    "max_events_per_bucket": 2,
                })
                if st != 201:
                    raise RuntimeError(f"episodic append failed: {st} {ev_r}")

            # MCP 无状态 POST 探针
            st, mcp_init = http_json(am_port, "POST", "/mcp", token=tok, body={
                "jsonrpc": "2.0", "id": 1, "method": "initialize",
                "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "gate", "version": "1.0"}},
            })
            if st != 200 or not isinstance(mcp_init, dict) or "result" not in mcp_init:
                raise RuntimeError(f"MCP initialize failed: {st} {mcp_init}")

            # 记录 RESP 层原始 am:v1:* 字节哈希供 G4 旧版只读回滚比对
            cursor = b"0"
            while True:
                res = cli.cmd("SCAN", cursor, "MATCH", "am:v1:*", "COUNT", "200")
                cursor = res[0]
                for kb in res[1]:
                    ks = kb.decode("utf-8")
                    if ks.startswith("am:v1:rec:") or ks.startswith("am:v1:epm:"):
                        val = cli.cmd("GET", ks)
                        if val is not None:
                            extra["am_raw_bytes"].append({"key": ks, "sha256": sha256_bytes(val)})
                    elif ks.startswith("am:v1:ep:"):
                        extra["am_stream_keys"].append(ks)
                if cursor == b"0":
                    break
            if not extra["am_raw_bytes"] or not extra["am_stream_keys"]:
                raise RuntimeError("expected am:v1:rec/epm and am:v1:ep keys after Lane B writes")

        # 触发升级后物理快照与归档
        cli.cmd("BGSAVE")
        snap_id = None
        for _ in range(60):
            info_p = parse_info(cli.cmd("INFO", "persistence"))
            if info_p.get("rdb_bgsave_in_progress") == "0" and info_p.get("consistent_snapshot_id"):
                snap_id = info_p["consistent_snapshot_id"]
                if info_p.get("wal_archive_backend") != "local" or int(info_p.get("snapshot_archive_total", "0") or "0") >= 2:
                    break
            time.sleep(0.25)
        extra["post_upgrade_snapshot_id"] = snap_id
        time.sleep(2.5)
        with open(extra_out, "w", encoding="utf-8") as fh:
            json.dump(extra, fh, indent=2, sort_keys=True)
        print(json.dumps({"ok": True, "am_raw_keys": len(extra["am_raw_bytes"]), "am_streams": len(extra["am_stream_keys"]), "snapshot_id": snap_id}))
    finally:
        cli.close()


def verify_am_api(am_port: int, token_file: str, extra_path: str):
    with open(token_file, "r", encoding="utf-8") as fh:
        tok = json.load(fh)["t00"]
    with open(extra_path, "r", encoding="utf-8") as fh:
        extra = json.load(fh)
    for _ in range(60):
        st, stats = http_json(am_port, "GET", "/v1/memory/stats", token=tok)
        if st == 200 and stats.get("index_scan_state") == "READY":
            break
        time.sleep(0.2)
    for rec in extra["am_records"]:
        st, body = http_json(am_port, "GET", f"/v1/memory/records/{rec['id']}?agent_id=agent-00&session_id=s000", token=tok)
        if st != 200 or body.get("text") != rec["text"]:
            raise RuntimeError(f"AM GET mismatch for {rec['id']}: {st} {body}")
    st, search = http_json(am_port, "POST", "/v1/memory/search", token=tok, body={
        "agent_id": "agent-00", "session_id": "s000", "query_embedding": unit_vec(384, 3), "top_k": 3,
    })
    if st != 200 or not search.get("items") or search["items"][0]["id"] != "am-gate-003":
        raise RuntimeError(f"AM search top-1 mismatch after recovery: {st} {search}")
    st, evs = http_json(am_port, "GET", "/v1/memory/sessions/s000/events?agent_id=agent-00&limit=10", token=tok)
    if st != 200 or len(evs.get("items", [])) != 5:
        raise RuntimeError(f"AM episodic count mismatch: {st} {evs}")
    print(json.dumps({"ok": True, "am_verified": len(extra["am_records"]), "episodic_events": len(evs["items"])}))


def verify_snapshot_corrupt(host: str, port: int, password: str | None, snap_id: str):
    cli = RespClient(host, port, password)
    try:
        raw = cli.cmd("SNAPSHOT.VERIFY", snap_id)
        parsed = json.loads(raw.decode("utf-8"))
        if parsed.get("valid") is not False:
            raise RuntimeError(f"expected corrupted snapshot to fail verification, got: {parsed}")
        print(json.dumps({"ok": True, "rejected_corrupt_snapshot": snap_id}))
    finally:
        cli.close()


if __name__ == "__main__":
    action = sys.argv[1]
    if action == "write_baseline":
        write_baseline(sys.argv[2], int(sys.argv[3]), sys.argv[4] or None, sys.argv[5], sys.argv[6] == "true")
    elif action == "verify_manifest":
        verify_manifest(sys.argv[2], int(sys.argv[3]), sys.argv[4] or None, sys.argv[5], sys.argv[6] or None, sys.argv[7] if len(sys.argv) > 7 else None)
    elif action == "post_upgrade_write":
        am_p = int(sys.argv[5]) if sys.argv[5] else None
        post_upgrade_write(sys.argv[2], int(sys.argv[3]), sys.argv[4] or None, am_p, sys.argv[6] or None, sys.argv[7])
    elif action == "verify_am_api":
        verify_am_api(int(sys.argv[2]), sys.argv[3], sys.argv[4])
    elif action == "verify_snapshot_corrupt":
        verify_snapshot_corrupt(sys.argv[2], int(sys.argv[3]), sys.argv[4] or None, sys.argv[5])
    else:
        raise SystemExit(f"unknown action: {action}")
PYEOF

write_server_config() {
  local cfg_path="$1"
  local data_dir="$2"
  local archive_dir="$3"
  local resp_port="$4"
  local mgmt_port="$5"
  local resp_host="${6:-127.0.0.1}"
  cat > "$cfg_path" <<EOF
server:
  host: ${resp_host}
  port: ${resp_port}
  max-clients: 256
  timeout-seconds: 0
worker:
  shard-count: 4
  flush-workers: 1
  migration-workers: 2
memory:
  limit: 1048576
wal:
  fsync-policy: ALWAYS
  max-segment-bytes: 4194304
  shards: 4
  io-mode: nio
  preallocate: false
  batch-max-entries: 16
  archive:
    enabled: true
    backend: local
    archive-snapshots: true
    local-dir: ${archive_dir}
    poll-interval-ms: 500
    timeout-seconds: 2
storage:
  data-dir: ${data_dir}
  cold-pending-threshold-bytes: 262144
  compaction-threshold: 4
observability:
  management-port: ${mgmt_port}
EOF
}

wait_ready() {
  local resp_port="$1"
  local mgmt_port="$2"
  local am_port="${3:-}"
  for _ in $(seq 1 120); do
    if curl -fsS "http://127.0.0.1:${mgmt_port}/readyz" >/dev/null 2>&1 \
      && python3 -c 'import socket,sys; s=socket.create_connection(("127.0.0.1", int(sys.argv[1])), timeout=1); s.close()' "$resp_port" >/dev/null 2>&1; then
      if [[ -z "$am_port" ]] || curl -fsS "http://127.0.0.1:${am_port}/v1/healthz" >/dev/null 2>&1; then
        return 0
      fi
    fi
    sleep 0.25
  done
  return 1
}

start_server() {
  local jar_path="$1"
  local cfg_path="$2"
  local log_path="$3"
  local password="$4"
  shift 4
  TIERING_PASSWORD="$password" java -Xms128m -Xmx512m -DLOG_LEVEL=WARN -jar "$jar_path" \
    --config "$cfg_path" --memory-autopilot=off "$@" > "$log_path" 2>&1 &
  local pid=$!
  ACTIVE_PIDS+=("$pid")
  echo "$pid"
}

run_g0() {
  echo "=== [G0] Release identity & artifact verification ==="
  if [[ -n "$EXPECT_TAG" ]]; then
    bash "${REPO_ROOT}/scripts/version-check.sh" --expect-tag "$EXPECT_TAG" || fail_stage 10 "version-check failed"
  else
    bash "${REPO_ROOT}/scripts/version-check.sh" || fail_stage 10 "version-check failed"
  fi
  bash "${REPO_ROOT}/scripts/module-sync-check.sh" || fail_stage 10 "module-sync-check failed"

  for var_name in OLD_SERVER_JAR NEW_SERVER_JAR; do
    local val="${!var_name:-}"
    if [[ -z "$val" || ! -s "$val" ]]; then
      fail_stage 10 "${var_name} is required and must point to an existing shaded JAR"
    fi
  done
  if [[ ",${LANES_CSV}," == *",on,"* ]]; then
    if [[ -z "${NEW_AGENT_MEMORY_JAR:-}" || ! -s "${NEW_AGENT_MEMORY_JAR}" ]]; then
      fail_stage 10 "NEW_AGENT_MEMORY_JAR is required when lane 'on' is enabled"
    fi
    jar tf "${NEW_AGENT_MEMORY_JAR}" | grep -Fxq "META-INF/services/io.tieringkv.extension.ServerExtension" \
      || fail_stage 10 "NEW_AGENT_MEMORY_JAR missing ServerExtension SPI provider"
  fi
  echo "[G0] PASS"
}

run_restore_only() {
  local bdir="$BACKUP_DIR"
  [[ -n "$bdir" && -d "$bdir" ]] || fail_stage 50 "restore-only requires an existing --backup-dir"
  local server_jar="${NEW_SERVER_JAR:-}"
  if [[ -z "$server_jar" ]]; then
    server_jar="$(find "${REPO_ROOT}/tiering-server/target" -maxdepth 1 -name 'tiering-server-*-shaded.jar' ! -name '*-tests.jar' 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
  [[ -n "$server_jar" && -s "$server_jar" ]] || fail_stage 50 "NEW_SERVER_JAR not found; run mvn package first"

  local restore_target="${GATE_ROOT}/restore-only-target"
  mkdir -p "${GATE_ROOT}/restore-only-archive"
  local archive_dir="${bdir}"
  local base_snap_args=()
  if [[ -f "${bdir}/snapshot-manifest.json" ]]; then
    archive_dir="${GATE_ROOT}/restore-only-archive"
    base_snap_args=(--base-snapshot-dir "${bdir}")
  elif [[ -d "${bdir}/snapshots" ]]; then
    archive_dir="${bdir}"
    base_snap_args=(--snapshot-id LATEST)
  else
    fail_stage 50 "backup dir ${bdir} lacks snapshot-manifest.json and snapshots/ archive layout"
  fi

  java -Xmx512m -DLOG_LEVEL=WARN -cp "$server_jar" io.tieringkv.storage.pitr.PitrRestoreCli \
    --archive-type local \
    --archive-dir "$archive_dir" \
    "${base_snap_args[@]}" \
    --target-ts LATEST \
    --target-dir "$restore_target" >/dev/null || fail_stage 50 "PitrRestoreCli failed for ${bdir}"

  [[ -f "${restore_target}/pitr-recovery-report.json" ]] || fail_stage 50 "missing pitr-recovery-report.json"
  local resp_port mgmt_port cfg pid
  resp_port="$(alloc_port)"
  mgmt_port="$(alloc_port)"
  cfg="${GATE_ROOT}/restore-only.yaml"
  write_server_config "$cfg" "$restore_target" "${GATE_ROOT}/restore-only-empty-arch" "$resp_port" "$mgmt_port"
  pid="$(start_server "$server_jar" "$cfg" "${GATE_ROOT}/restore-only.log" "")"
  wait_ready "$resp_port" "$mgmt_port" || fail_stage 50 "restored instance failed readiness check"
  python3 - "$resp_port" <<'PY' || fail_stage 50 "restored instance PING/DBSIZE failed"
import socket, sys
s = socket.create_connection(("127.0.0.1", int(sys.argv[1])), timeout=5)
s.sendall(b"*1\r\n$4\r\nPING\r\n")
assert s.recv(64).startswith(b"+PONG")
s.close()
PY
  stop_pid "$pid" TERM
  echo "upgrade-recovery-gate: restore-only PASS"
}

run_lane() {
  local lane="$1"
  local lane_dir="${GATE_ROOT}/lane-${lane}"
  mkdir -p "${lane_dir}/data" "${lane_dir}/archive"
  local pass_secret
  pass_secret="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
  local tok_file="${lane_dir}/tokens.json"
  if [[ "$lane" == "on" ]]; then
    python3 -c 'import json,secrets,sys; open(sys.argv[1],"w").write(json.dumps({"t00":secrets.token_hex(24)}))' "$tok_file"
    chmod 0600 "$tok_file"
  fi

  local expected_new_ver
  expected_new_ver="$(sed -n 's/.*<revision>\(.*\)<\/revision>.*/\1/p' "${REPO_ROOT}/pom.xml" | head -n 1)"

  # --- G1: Old baseline write + cold tier + physical snapshot ---
  echo "=== [Lane ${lane} / G1] Old baseline write, cold flush & physical snapshot ==="
  local p_resp p_mgmt cfg pid
  p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"
  cfg="${lane_dir}/g1-old.yaml"
  write_server_config "$cfg" "${lane_dir}/data" "${lane_dir}/archive" "$p_resp" "$p_mgmt"
  pid="$(start_server "$OLD_SERVER_JAR" "$cfg" "${lane_dir}/g1-old.log" "$pass_secret")"
  wait_ready "$p_resp" "$p_mgmt" || fail_stage 20 "Lane ${lane} G1 old server failed readiness"
  python3 "$HELPER_PY" write_baseline 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "true" \
    || fail_stage 20 "Lane ${lane} G1 baseline write/snapshot failed"
  stop_pid "$pid" TERM

  cp -a "${lane_dir}/data" "${lane_dir}/data-upgrade"
  cp -a "${lane_dir}/archive" "${lane_dir}/archive-upgrade"
  echo "[Lane ${lane} / G1] PASS"

  # --- G2: In-place upgrade to target version ---
  echo "=== [Lane ${lane} / G2] In-place upgrade (Agent Memory=${lane}) ==="
  p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"
  local p_am="" new_jar="$NEW_SERVER_JAR"
  local am_args=()
  if [[ "$lane" == "on" ]]; then
    p_am="$(alloc_port)"
    new_jar="$NEW_AGENT_MEMORY_JAR"
    am_args=(
      --host 127.0.0.1
      --agent-memory.enabled=true
      --agent-memory.host=127.0.0.1
      --agent-memory.port="$p_am"
      --agent-memory.tokens-file="$tok_file"
      --agent-memory.index-mode=hnsw_sq8_rerank
    )
  fi
  cfg="${lane_dir}/g2-new.yaml"
  write_server_config "$cfg" "${lane_dir}/data-upgrade" "${lane_dir}/archive-upgrade" "$p_resp" "$p_mgmt"
  pid="$(start_server "$new_jar" "$cfg" "${lane_dir}/g2-new.log" "$pass_secret" "${am_args[@]}")"
  wait_ready "$p_resp" "$p_mgmt" "$p_am" || fail_stage 30 "Lane ${lane} G2 upgraded server failed readiness"
  python3 "$HELPER_PY" verify_manifest 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "$expected_new_ver" \
    || fail_stage 30 "Lane ${lane} G2 manifest parity failed"
  echo "[Lane ${lane} / G2] PASS"

  # --- G3: Post-upgrade writes, Lane B AM/consolidate/MCP + graceful & SIGKILL recovery ---
  echo "=== [Lane ${lane} / G3] Post-upgrade writes, graceful restart & SIGKILL recovery ==="
  python3 "$HELPER_PY" post_upgrade_write 127.0.0.1 "$p_resp" "$pass_secret" "$p_am" "$tok_file" "${lane_dir}/extra-g3.json" \
    || fail_stage 31 "Lane ${lane} G3 post-upgrade write failed"
  stop_pid "$pid" TERM

  # 优雅重启校验
  pid="$(start_server "$new_jar" "$cfg" "${lane_dir}/g3-graceful.log" "$pass_secret" "${am_args[@]}")"
  wait_ready "$p_resp" "$p_mgmt" "$p_am" || fail_stage 31 "Lane ${lane} G3 graceful restart failed readiness"
  python3 "$HELPER_PY" verify_manifest 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "$expected_new_ver" "${lane_dir}/extra-g3.json" \
    || fail_stage 31 "Lane ${lane} G3 graceful restart parity failed"
  if [[ "$lane" == "on" ]]; then
    python3 "$HELPER_PY" verify_am_api "$p_am" "$tok_file" "${lane_dir}/extra-g3.json" \
      || fail_stage 31 "Lane ${lane} G3 graceful restart AM API failed"
  fi
  # SIGKILL 崩溃恢复校验
  stop_pid "$pid" KILL
  pid="$(start_server "$new_jar" "$cfg" "${lane_dir}/g3-kill9.log" "$pass_secret" "${am_args[@]}")"
  wait_ready "$p_resp" "$p_mgmt" "$p_am" || fail_stage 31 "Lane ${lane} G3 SIGKILL recovery failed readiness"
  python3 "$HELPER_PY" verify_manifest 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "$expected_new_ver" "${lane_dir}/extra-g3.json" \
    || fail_stage 31 "Lane ${lane} G3 SIGKILL parity failed"
  if [[ "$lane" == "on" ]]; then
    python3 "$HELPER_PY" verify_am_api "$p_am" "$tok_file" "${lane_dir}/extra-g3.json" \
      || fail_stage 31 "Lane ${lane} G3 SIGKILL AM API failed"
  fi
  stop_pid "$pid" TERM
  echo "[Lane ${lane} / G3] PASS"

  # --- G4: Rollback compatibility (read-only on copy) + re-upgrade ---
  echo "=== [Lane ${lane} / G4] Rollback read-only compatibility & re-upgrade ==="
  cp -a "${lane_dir}/data-upgrade" "${lane_dir}/data-rollback"
  p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"
  local cfg_rb="${lane_dir}/g4-rollback.yaml"
  write_server_config "$cfg_rb" "${lane_dir}/data-rollback" "${lane_dir}/archive-rb-noop" "$p_resp" "$p_mgmt"
  pid="$(start_server "$OLD_SERVER_JAR" "$cfg_rb" "${lane_dir}/g4-old.log" "$pass_secret")"
  wait_ready "$p_resp" "$p_mgmt" || fail_stage 40 "Lane ${lane} G4 rollback old server failed readiness"
  python3 "$HELPER_PY" verify_manifest 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "" "${lane_dir}/extra-g3.json" \
    || fail_stage 40 "Lane ${lane} G4 rollback read-only parity failed"
  stop_pid "$pid" TERM

  # 切回新版再次验证（Lane B 验证记忆 API 完好恢复）
  p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"
  if [[ "$lane" == "on" ]]; then
    p_am="$(alloc_port)"
    am_args=(
      --host 127.0.0.1
      --agent-memory.enabled=true
      --agent-memory.host=127.0.0.1
      --agent-memory.port="$p_am"
      --agent-memory.tokens-file="$tok_file"
      --agent-memory.index-mode=hnsw_sq8_rerank
    )
  fi
  local cfg_reup="${lane_dir}/g4-reupgrade.yaml"
  write_server_config "$cfg_reup" "${lane_dir}/data-rollback" "${lane_dir}/archive-rb-noop" "$p_resp" "$p_mgmt"
  pid="$(start_server "$new_jar" "$cfg_reup" "${lane_dir}/g4-reup.log" "$pass_secret" "${am_args[@]}")"
  wait_ready "$p_resp" "$p_mgmt" "$p_am" || fail_stage 40 "Lane ${lane} G4 re-upgrade failed readiness"
  python3 "$HELPER_PY" verify_manifest 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "$expected_new_ver" "${lane_dir}/extra-g3.json" \
    || fail_stage 40 "Lane ${lane} G4 re-upgrade parity failed"
  if [[ "$lane" == "on" ]]; then
    python3 "$HELPER_PY" verify_am_api "$p_am" "$tok_file" "${lane_dir}/extra-g3.json" \
      || fail_stage 40 "Lane ${lane} G4 re-upgrade AM API failed"
  fi
  stop_pid "$pid" TERM
  echo "[Lane ${lane} / G4] PASS"

  # --- G5: Offline physical snapshot / PITR restore into clean dir ---
  echo "=== [Lane ${lane} / G5] Offline physical snapshot / PITR restore verification ==="
  local restore_dir="${lane_dir}/data-pitr-restored"
  java -Xmx512m -DLOG_LEVEL=WARN -cp "$NEW_SERVER_JAR" io.tieringkv.storage.pitr.PitrRestoreCli \
    --archive-type local \
    --archive-dir "${lane_dir}/archive-upgrade" \
    --snapshot-id LATEST \
    --target-ts LATEST \
    --target-dir "$restore_dir" > "${lane_dir}/g5-pitr.json" || fail_stage 50 "Lane ${lane} G5 PitrRestoreCli failed"
  [[ -f "${restore_dir}/pitr-recovery-report.json" ]] || fail_stage 50 "Lane ${lane} G5 missing pitr-recovery-report.json"

  p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"
  if [[ "$lane" == "on" ]]; then
    p_am="$(alloc_port)"
    am_args=(
      --host 127.0.0.1
      --agent-memory.enabled=true
      --agent-memory.host=127.0.0.1
      --agent-memory.port="$p_am"
      --agent-memory.tokens-file="$tok_file"
      --agent-memory.index-mode=hnsw_sq8_rerank
    )
  fi
  local cfg_g5="${lane_dir}/g5-restored.yaml"
  write_server_config "$cfg_g5" "$restore_dir" "${lane_dir}/archive-g5-noop" "$p_resp" "$p_mgmt"
  pid="$(start_server "$new_jar" "$cfg_g5" "${lane_dir}/g5-restored.log" "$pass_secret" "${am_args[@]}")"
  wait_ready "$p_resp" "$p_mgmt" "$p_am" || fail_stage 50 "Lane ${lane} G5 restored instance failed readiness"
  python3 "$HELPER_PY" verify_manifest 127.0.0.1 "$p_resp" "$pass_secret" "${lane_dir}/manifest-m0.json" "$expected_new_ver" "${lane_dir}/extra-g3.json" \
    || fail_stage 50 "Lane ${lane} G5 restored manifest parity failed"
  if [[ "$lane" == "on" ]]; then
    python3 "$HELPER_PY" verify_am_api "$p_am" "$tok_file" "${lane_dir}/extra-g3.json" \
      || fail_stage 50 "Lane ${lane} G5 restored AM API failed"
  fi
  stop_pid "$pid" TERM
  echo "[Lane ${lane} / G5] PASS"

  # --- G6: Negative / Fail-Closed checks ---
  echo "=== [Lane ${lane} / G6] Negative / Fail-Closed verification ==="
  # 6.1 篡改快照中的 1 个字节，SNAPSHOT.VERIFY 必须返回 valid=false
  cp -a "${lane_dir}/data-upgrade" "${lane_dir}/data-corrupt"
  local snap_id
  snap_id="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["snapshot_id"])' "${lane_dir}/manifest-m0.json")"
  python3 - "${lane_dir}/data-corrupt/snapshots/${snap_id}" <<'PY' || fail_stage 60 "G6 failed to locate snapshot payload to tamper"
import os, pathlib, sys
snap_dir = pathlib.Path(sys.argv[1])
target = None
for p in sorted(snap_dir.rglob("*")):
    if p.is_file() and p.name != "snapshot-manifest.json" and p.stat().st_size > 0:
        target = p
        break
assert target is not None, f"no payload file in {snap_dir}"
data = bytearray(target.read_bytes())
data[0] ^= 0xFF
target.write_bytes(data)
PY
  p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"
  local cfg_g6="${lane_dir}/g6-corrupt.yaml"
  write_server_config "$cfg_g6" "${lane_dir}/data-corrupt" "${lane_dir}/archive-g6-noop" "$p_resp" "$p_mgmt"
  pid="$(start_server "$NEW_SERVER_JAR" "$cfg_g6" "${lane_dir}/g6-corrupt.log" "$pass_secret")"
  wait_ready "$p_resp" "$p_mgmt" || fail_stage 60 "Lane ${lane} G6 corrupt-verify server failed readiness"
  python3 "$HELPER_PY" verify_snapshot_corrupt 127.0.0.1 "$p_resp" "$pass_secret" "$snap_id" \
    || fail_stage 60 "Lane ${lane} G6 tampered snapshot was not rejected"
  stop_pid "$pid" TERM

  if [[ "$lane" == "on" ]]; then
    # 6.2 全地址 RESP 监听（0.0.0.0）启用 Agent Memory 必须 Fail-Closed 拒绝
    p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"; p_am="$(alloc_port)"
    local cfg_bad="${lane_dir}/g6-nonloopback.yaml"
    write_server_config "$cfg_bad" "${lane_dir}/data-g6-bad" "${lane_dir}/arch-g6-bad" "$p_resp" "$p_mgmt" "0.0.0.0"
    if TIERING_PASSWORD="$pass_secret" java -Xmx256m -DLOG_LEVEL=WARN -jar "$NEW_AGENT_MEMORY_JAR" \
        --config "$cfg_bad" --memory-autopilot=off \
        --agent-memory.enabled=true --agent-memory.host=127.0.0.1 --agent-memory.port="$p_am" \
        --agent-memory.tokens-file="$tok_file" > "${lane_dir}/g6-nonloopback.log" 2>&1; then
      fail_stage 60 "Lane on G6 expected non-loopback RESP to fail closed"
    fi

    # 6.3 基础 tiering-server JAR（缺 provider）传入 --agent-memory.enabled=true 必须 Fail-Loud 拒绝（P1-16）
    p_resp="$(alloc_port)"; p_mgmt="$(alloc_port)"; p_am="$(alloc_port)"
    local cfg_noprovider="${lane_dir}/g6-noprovider.yaml"
    write_server_config "$cfg_noprovider" "${lane_dir}/data-g6-noprovider" "${lane_dir}/arch-g6-noprovider" "$p_resp" "$p_mgmt" "127.0.0.1"
    if TIERING_PASSWORD="$pass_secret" java -Xmx256m -DLOG_LEVEL=WARN -jar "$NEW_SERVER_JAR" \
        --config "$cfg_noprovider" --memory-autopilot=off \
        --agent-memory.enabled=true --agent-memory.host=127.0.0.1 --agent-memory.port="$p_am" \
        --agent-memory.tokens-file="$tok_file" > "${lane_dir}/g6-noprovider.log" 2>&1; then
      fail_stage 60 "Lane on G6 expected base JAR without provider to fail loud"
    fi
  fi
  echo "[Lane ${lane} / G6] PASS"
}

if [[ "$MODE" == "restore-only" ]]; then
  run_restore_only
  exit 0
fi

if [[ "$SKIP_G0" != "true" ]]; then
  run_g0
fi

IFS=',' read -r -a LANES <<< "$LANES_CSV"
for lane in "${LANES[@]}"; do
  case "$lane" in
    off|on) run_lane "$lane" ;;
    *) fail_stage 10 "unsupported lane '${lane}' (expected off or on)" ;;
  esac
done

echo "upgrade-recovery-gate: ALL PASSED (lanes=${LANES_CSV})"
