# Tiering-KV AI Agent Memory — v7.4.0 MVP-2 Architecture & v7.4.1 Frozen Contracts

> Applies to `tiering-agent-memory` (MVP-2, PR #10) and freezes forward-compatible disk/protocol/control-plane contracts (E1–E5) for `v7.4.1`.

---

## 1. MVP-2 Implemented Architecture (`tiering-agent-memory`)

### 1.1 Single-Direction Lock Order (Zero-Deadlock Invariant)

```text
Level 1: ScopeLocks (nsHash 256-stripe ReentrantReadWriteLock)
  ├──► KvMemoryRepository -> StorageEngine -> WAL L3
  └──► Level 2: NamespaceIndexCatalog.lock
         └──► Level 3: IndexBudgetManager.lock (unique leaf budget ledger)
                └──► Level 4: SegmentCatalog.lock (segment descriptors & cold state)
```

- All K1 scans and index/HNSW segment builds execute **outside** `NamespaceIndexCatalog.lock` and `IndexBudgetManager.lock`.
- Before scanning K1, `NamespaceIndexCatalog.buildAndRegisterLease` reserves lower-bound transient bytes (`BUILD` or `LOADING`) in `IndexBudgetManager`, rolling back automatically on exception, close, or commit failure.
- Active searches hold a pinned `NamespaceIndexBundle.IndexLease`. If eviction selects a pinned bundle, it enters `EVICTING_PINNED` (unlinked from new lookups while **retaining its accounted bytes in `IndexBudgetManager`** until the final `IndexLease.close()` reduces `pinCount` to `0`).

### 1.2 K2 Segmented HNSW/SQ8 & Adaptive Exact Fallback (D2-A)

- Reuses stateless public primitives from `tiering-storage` (`VectorDistanceKernel.active()` pure Java 25 4-way `Math.fma` and `ScalarQuantizerSq8.quantizeUnitInto`), with zero `--add-modules` and zero changes to core 4 modules' data structures or disk formats.
- Default `agent-memory.index-mode=exact` preserves exact cosine (`recall@10 = 1.0`).
- Opt-in ANN modes:
  - `hnsw_sq8_rerank` (recommended ANN default): SQ8 graph navigation + FP32 Stage-2 exact rerank (`recall@10 >= 0.90` unfiltered); filtered/hybrid queries run in-memory FP32 exact fallback (`recall@10 = 1.0`).
  - `hnsw_sq8` (memory-saving tier): SQ8 vectors only (~75% lower vector RAM); filtered/hybrid queries fall back to bounded streaming exact search (`recall@10 = 1.0`).
  - `hnsw`: FP32 segmented HNSW graph.
- Small segments (`<= agent-memory.hnsw-exact-threshold`, default `256`), `metadata_equals`, non-pure-cosine scoring, filtered queries, or high tombstone ratios (`> 30%`) fall back automatically to exact scoring. Every candidate is re-verified against authoritative K1 (`live / version / TTL / scope`) and sorted by `score desc, id asc`.

### 1.3 K3 Hard Budget Ledger & Evictable Cold Segments (D3-A)

- `IndexBudgetManager` enforces both `globalBudgetBytes` (`agent-memory.index-budget-bytes`, default 256 MiB) and per-tenant hard quotas (`agent-memory.enforce-tenant-quota=true` by default). Under tenant quota enforcement, eviction selects unpinned victims strictly within the requesting tenant so Tenant A cannot evict Tenant B.
- Accounted categories: `hot`, `delta`, `segment`, `manifest`, `tombstone`, `build`, `loading`.
- Evicted namespaces transition to `COLD_EVICTED` in `SegmentCatalog` (reconstructable from K1; **no cold segment metadata is ever written to K1 TLV**).
- `include_cold=false` skips reloading `COLD_EVICTED` namespaces (returning `notice: "cold segments skipped (include_cold=false)"`).

### 1.4 Deterministic `consolidate` (S5)

- Endpoint: `POST /v1/memory/consolidate` (strict whitelist: `tenant_id`, `agent_id`, `session_id`, `kinds`, `dry_run`, `max_groups`; `dry_run` defaults to `false`, `max_groups` defaults to `256` in `[1, 1000]`).
- Executed under `ScopeLocks.writeLock(nsHash)`:
  - Groups by `(tenant, agent, session, kind, canonicalText)` where `canonicalText` trims and collapses consecutive whitespace to a single ASCII space while preserving case.
  - Winner total order: `version desc -> updatedAtMillis desc -> id asc`.
  - Deterministic merge: `importance = max`, `createdAt = min`, `ttl = permanent if any member has no expiry else max(expiresAt)`, sorted deduplicated `tags` (`<= 64`), lossless preservation of winner `extTlvEntries`.
  - Crash-safe re-entrant apply: write K1 winner first -> version-conditional delete of K1 losers (`deleteRecordIfVersionMatches`) -> increment `namespaceGeneration` and invalidate stale K3 segments. Re-running `consolidate` is strictly idempotent.

### 1.5 Stateless MCP Streamable HTTP & Loopback Stdio Bridge (S6 / D5-A)

- Mounted on the same `HttpMemoryServer` loopback port at `POST /mcp` (registered in declarative `HttpMemoryServer.ROUTES`, behind the unified Bearer authentication & query-tenant gate).
- Stateless JSON-only POST (`GET`/`PUT`/`DELETE` -> `405`, `Allow: POST`; no SSE streams; no `Mcp-Session-Id`).
- Protocol version: `2025-03-26` primary + `MCP-Protocol-Version` header negotiation compatible with `2025-06-18`.
- Transport & security gates: `Origin` validation (absent allowed; present must resolve strictly to loopback or match `agent-memory.mcp-allowed-origins`, else `403`), `Content-Type: application/json` (`415`), `Accept` requiring `application/json` or `*/*` (`406`), `tenant_id` forbidden in MCP tool arguments (`403`), zero `SlowLog` integration, and unified `<= maxSearchResponseBytes (32 KiB)` final UTF-8 byte enforcement across all 8 tools (`memory_put`, `memory_get`, `memory_delete`, `memory_search`, `memory_stats`, `memory_consolidate`, `memory_append_event`, `memory_recent_events`), `tools/list`, and JSON-RPC error envelopes.
- `McpStdioBridge`: loopback-only thin HTTP proxy; forbids `--token`/`-t` CLI arguments; reads bearer token from `TIERING_AGENT_MEMORY_TOKEN` or `--token-file`; writes pure NDJSON JSON-RPC to `stdout` and sanitized error codes (zero secrets/paths) to `stderr`.

### 1.6 New MVP-2 Configuration Keys

| Key | Default | Notes |
| :--- | :--- | :--- |
| `agent-memory.index-mode` | `exact` | `exact` \| `hnsw` \| `hnsw_sq8` \| `hnsw_sq8_rerank` |
| `agent-memory.hnsw-m` | `16` | `[4, 64]` |
| `agent-memory.hnsw-ef-construction` | `64` | `[8, 512]` |
| `agent-memory.hnsw-ef-search` | `48` | `[8, 512]` |
| `agent-memory.hnsw-exact-threshold` | `256` | `[0, 10000]`; segments `<=` threshold use exact scan |
| `agent-memory.segment-max-records` | `2048` | `[16, 100000]` |
| `agent-memory.enforce-tenant-quota` | `true` | Hard per-tenant memory isolation |
| `agent-memory.mcp-enabled` | `true` | Mounts `POST /mcp` on the loopback HTTP server |
| `agent-memory.mcp-allowed-origins` | `""` | Optional comma-separated extra allowed `Origin` values |

---

## 2. E1 Frozen K1 `HAS_EXT_TLV` Tag Registry

Wire format inside existing AM v1 `FLAG_HAS_EXT_TLV` (`1 << 4`, no format version bump, never set when empty):
`u32(extTotalLen)` followed by repeated `u16 BE tag | u32 BE len | byte[len] value` (`<= 64` entries, `<= 64 KiB` total).

| Range | Allocation | Reader Policy |
| :--- | :--- | :--- |
| `0x0000..0x00FF` | Test / reserved | Preserve in original order on round-trip |
| `0x0100..0x01FF` | Identity / evolution (`0x0101 slot_key`, `0x0102 supersedes_id`, `0x0103 superseded_by_id`) | Preserve in original order on round-trip |
| `0x0200..0x02FF` | Retrieval annotations | Preserve in original order on round-trip |
| `0x0300..0x03FF` | Consolidation provenance | Preserve in original order on round-trip |
| `0x0400..0x7FFF` | Future non-critical extensions | Preserve unknown tags verbatim on round-trip |
| `0x8000..0xFFFF` | Critical extensions (`CRITICAL_TAG_MASK = 0x8000`) | **Fail-Closed**: unknown critical tag throws `CorruptRecordException` |

---

## 3. E4 v7.4.1 Retrieval & Slot Evolution Contract (Implemented in v7.4.1 PR-1)

> `/v1/healthz` and `/v1/memory/stats` now advertise `features.slot_evolution=true`, `features.explain=true`, `features.max_context_bytes=true`. Both REST (`/v1/memory/*`) and MCP (`POST /mcp`, tools `memory_put` and `memory_search`) enforce the same semantics, and the Python SDK (`integrations/python`) negotiates these capabilities via `features` before sending v7.4.1 parameters (failing closed with `unsupported_feature` against older v7.4.0 servers).

- **Slot Evolution (`slot_key` / `supersedes_id` / `include_superseded`)**:
  - Stored in K1 `HAS_EXT_TLV` (`0x0101 slot_key`, `0x0102 supersedes_id`, `0x0103 superseded_by_id`), never stuffed into user `metadata`.
  - `RecordCodec.decodeHeaderOnly()` skips text and metadata without allocating embeddings to extract `0x0101`/`0x0102`/`0x0103` during startup scan, deterministically restoring active slot heads and superseded sets across restarts and `kill -9`.
  - Immutable-chain head model under `ScopeLocks.writeLock(nsHash)`: writing a new record with an existing `slot_key` creates a new record ID with `supersedes_id = previousHeadId` and marks the prior head with `0x0103 superseded_by_id = newRecordId`. Explicit `supersedes_id` mismatch, overwriting an existing ID with `slot_key`, or mutating a superseded historical record returns `409 conflict`. Deleting or expiring an active head clears the slot without resurrecting superseded entries.
  - Per-namespace slot metadata (`slotHeads` / `recordSlotKey` / `supersededIds`) is bounded by `maxRecordsPerNamespace`, accounted under `IndexBudgetManager` (`MANIFEST` category), and released when a namespace empties.
  - `consolidate` isolates duplicate groups by `slot_key` and skips superseded historical records so lineage chains are never broken.
  - Default search returns active heads only (`include_superseded=false`); explicit `include_superseded=true` exposes historical chain entries; `slot_key` filters hits to a specific logical slot.
- **Explainable Scoring (`explain`)**:
  - Optional boolean on `POST /v1/memory/search` (and MCP `memory_search`); when enabled, attaches per-hit additive `explain: { similarity, similarity_term, importance_term, recency_term, total_score, source }` matching `HybridScorer.combinedScore` identically with zero tenant/token/vector leakage.
- **Context Budget (`max_context_bytes`)**:
  - Optional integer (`[1, 1_048_576]`) on `POST /v1/memory/search` (and MCP `memory_search`), strictly enforced with UTF-8 codepoint/surrogate-safe truncation inside the unified `<= 32 KiB` response cap (`min(max_context_bytes, maxSearchResponseBytes)`), reporting additive `context_bytes` and `context_truncated`. MCP double-wrapping (`content[0].text` + `structuredContent`) shares the same truncation guard and never returns HTTP 500.
  - `max_context_tokens` remains reserved in name only and is strictly rejected with `422 validation_error`.

---

## 4. E5 Frozen v7.4.1 Console Memory Control-Plane Contract (Option A, Zero Stubs in v7.4.0)

- **Connectivity Architecture (Option A)**: `console-server` acts as a BFF calling `tiering-agent-memory` via a same-Pod / sidecar authenticated loopback proxy (preserving `tiering-agent-memory`'s loopback-only data plane without exposing plaintext HTTP outside loopback and without adding RESP `MEM.*` commands to core hot paths).
- **Credential Persistence (Flyway V18)**: Dedicated Memory binding table storing `encrypted_token TEXT` encrypted via `InstanceCredentialCipher` (AES-GCM), exposing only boolean `hasToken` in DTOs. Writes MUST fail closed if encryption key management is inactive (never storing plaintext fallback tokens).
- **API, RBAC & Audit Contract**:
  - Endpoints under `/api/v1/memory/**` wrapped in standard `ApiResponse<T>`.
  - RBAC: read endpoints (`ADMIN`, `OPS`); mutation/consolidate endpoints (`ADMIN`, `OPS`); binding/token management (`ADMIN` only); Console API Keys either explicitly scoped (`memory:read` / `memory:write`) or denied by default.
  - Audit: every endpoint uses `AuditService.record(...)` (strict fail-closed) with `MEMORY_*` action prefixes; **zero occurrences** of `recordBestEffort` (even in comments) in new memory control-plane code.
  - PR #8 Gate Checklist when landing v7.4.1: update `ControllerSecurityInvariantTest`, `OpenApiSnapshotTest` (`docs/api/openapi.json`), `CanarySecretLeakGateTest` (inject encrypted Memory bearer token canary), `PublicEndpointAntiAmplificationTest`, and `console-web` router + `DefaultLayout.vue` `GROUP_OF`.
