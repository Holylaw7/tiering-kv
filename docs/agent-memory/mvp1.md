# Tiering-KV AI Agent Memory Adapter (v7.4.0 Innovation B · MVP-1)

## 1. Scope & Honest Boundaries

- **Positioning**: Optional `tiering-agent-memory` module packaged as an independent shaded JAR (`tiering-agent-memory-<version>-shaded.jar`) running in a single Java 25 process without external databases, vector stores, or model services. (The base `tiering-server` shaded JAR and base Docker images do **not** bundle `tiering-agent-memory`.)
- **Included in MVP-1**:
  - Startup-only `ServerExtension` SPI (`tiering-server`); default `agent-memory.enabled=false` short-circuits immediately with zero threads, zero ports, zero index objects, and zero extra RESP commands.
  - **K1 Record Lifecycle**: Single-KV binary encoding (`am:v1:rec:<nsHash>:<id>`, magic `'A','M'`, CRC32C, tail binary float32 embedding, forward-compatible TLV extension flag). Authoritative WAL/KV write-first, liveness/version/TTL recheck on read hits.
  - **K2 ExactFlatIndex**: Per-namespace lazy-loaded contiguous `float[]` SoA index (default cap 10,000 records/namespace, hard `capacity <= maxCapacity` cap with expired-slot reclamation), zero query-time `float[]` clone, filter-before-topK (`Set`-backed tag filter, ≤ 64 tags/record and ≤ 64 `required_tags`), exact double-precision cosine default (`recall@10 = 1.0`) plus opt-in hybrid weights (`w_sim`, `w_imp`, `w_rec`), global `index_budget_bytes` LRU eviction (accounting for vectors, arrays, refs, `freeSlots`, and string/tag heap overhead), and bounded `top_k` streaming fallback.
  - **Working Memory**: `GET /v1/memory/records/{id}?touch_ttl_ms=<ms>` atomic extend-only sliding TTL.
  - **Episodic Memory**: Bucketed `ValueType.STREAM` (`StreamCodec`) per session (`am:v1:ep:<nsHash>:<sessHash>:<bucket>`) with bounded bucket length (request override cannot exceed server config), bucket cap, whole-bucket TTL, normalized `after_id` cursor (≤ 64 chars), and strict ≤ 32 KiB JSON-serialized response enforcement.
  - **Loopback HTTP/JSON Data Plane** (JDK built-in `HttpServer`, independent port, strict loopback bind, authenticate-before-body with 4 KiB `Authorization` header cap and bounded request/response timeouts, Bearer token -> tenant + allowed agents binding, 2 MiB request cap, 32 KiB search/events response cap, `top_k <= 20`, structured `OpsStructuredLog` with `X-Request-Id`, 1s CAS rate-limited auth WARN logs, and zero plaintext token/memory logging).
  - **Thin Python Adapter** (`integrations/python/tiering_agent_memory/`, stdlib-only).
- **Explicitly Deferred to v7.4.1+**: RESP `MEM.*` commands, `slot_key`/`supersedes_id` fact evolution, explainable scoring, `max_context_bytes`, Console Memory UI (see [mvp2-and-v741-contracts.md](mvp2-and-v741-contracts.md) for the v7.4.0 MVP-2 implementation of HNSW/SQ8, hard-budget segments, `consolidate`, stateless `/mcp`, and frozen E1–E5 contracts).

## 2. Threat Model & Semantic Notes

- **RESP Trusted Admin Plane (AM-P0-01)**: In MVP-1, K1 and Episodic records share the underlying `StorageEngine` keyspace (`am:v1:*`) with the RESP KV engine without modifying RESP hot paths. **The RESP port MUST be treated as a trusted administrator/internal plane** and never exposed to untrusted callers. To prevent accidental deployment with unauthenticated `0.0.0.0:6379` RESP, `AgentMemoryExtension` enforces a **Fail-Closed startup guard**: when `agent-memory.enabled=true`, startup is refused unless RESP `server.host` resolves exclusively to loopback **and** `server.password` is configured. Setting `agent-memory.allow-insecure-resp=true` bypasses this guard with a warning and is intended strictly for local development or controlled loopback benchmarking.
- **HTTP Loopback Confidentiality**: The HTTP/JSON data plane binds exclusively to loopback over plaintext HTTP with Bearer tokens; restrict host access and token file permissions (`chmod 600`) accordingly.
- **`idempotency_key` Semantics (AM-P2-17)**: Deduplication receipts are maintained in a bounded in-process LRU window (`agent-memory.max-idempotency-entries`, default `10,000`) and are **best-effort within the current process lifetime**. Replays after process restart, LRU eviction, explicit deletion, or TTL expiry are treated as new writes.
- **`include_cold` Field (O-01)**: Accepted in `POST /v1/memory/search` for forward API compatibility (default `true`). In MVP-1, `TieringReadStorageEngine` transparently serves cold SSTable entries during index rebuilds and streaming scans; `include_cold=false` does not skip cold-tiered records and is reserved for future hot-only tier filtering.

## 3. Configuration

Precedence: `CLI (--agent-memory.*) > -D (tieringkv.agent-memory.*) > ENV (TIERING_AGENT_MEMORY_*) > YAML (agent-memory:) > defaults`.

| Key | Default | Notes |
|---|---|---|
| `agent-memory.enabled` | `false` | Evaluated first; when `false`, all other extension fields are skipped |
| `agent-memory.host` | `127.0.0.1` | Strictly validated to resolve exclusively to loopback |
| `agent-memory.port` | `0` | `0` binds an ephemeral loopback port; never reuse `management-port` |
| `agent-memory.tokens-file` | *(required when enabled)* | Supports `{"t00": "<token>"}` or `{"tokens": [{"token":"...","tenant":"t00","agents":["agent-00"]}]}`; duplicate tokens rejected Fail-Closed; non-wildcard tokens must supply `agent_id` on `/v1/memory/stats` |
| `agent-memory.allow-insecure-resp` | `false` | Local dev/benchmark escape hatch only; when `false`, RESP must bind loopback and set `server.password` |
| `agent-memory.port-file` | *(optional)* | Atomically writes the bound port after startup; rolls back HTTP listener on failure |
| `agent-memory.index-budget-bytes` | `268435456` (256 MiB) | Global `ExactFlatIndex` heap budget; LRU evicts cold namespaces when reached |
| `agent-memory.max-records-per-namespace` | `10000` | Exceeding cap fails fast with `422 capacity_exceeded` |
| `agent-memory.max-idempotency-entries` | `10000` | Bounded in-process LRU cap for `idempotency_key` receipts (best-effort) |

## 4. Running with the Shaded JAR

Recommended production/local loopback setup (RESP bound to `127.0.0.1` with `TIERING_PASSWORD` configured):

```bash
TIERING_PASSWORD="replace-with-strong-admin-password" \
java -jar tiering-agent-memory/target/tiering-agent-memory-7.4.0-shaded.jar \
  --config config/application.yaml \
  --host 127.0.0.1 \
  --agent-memory.enabled=true \
  --agent-memory.host=127.0.0.1 \
  --agent-memory.port=18080 \
  --agent-memory.tokens-file=/path/to/tokens.json
```

For isolated local development or loopback benchmarking without RESP auth, add `--agent-memory.allow-insecure-resp=true` explicitly.
