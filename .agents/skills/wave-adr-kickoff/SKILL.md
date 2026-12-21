---
name: wave-adr-kickoff
description: >-
  Use when starting a new Tiering-KV engineering wave, feature, or optimization
  to enforce read-only codebase discovery, global architecture redlines, ADR
  drafting under docs/adr/, and falsification test planning before writing any
  implementation code.
---

# Tiering-KV Wave Kickoff & ADR Drafting

## Core Rule: Read-Only First

When starting a new Wave or non-trivial architectural change, **DO NOT modify
production code or tests** until read-only discovery is complete and the ADR /
scope decision is approved (Go/No-Go).

## Step 1: Read-Only Codebase Discovery

Inspect the actual repository before proposing any design:

1. **Locate all affected modules**: check across the full multi-module tree
   (`tiering-protocol`, `tiering-storage`, `tiering-server`, `tiering-cluster`,
   `tiering-operator`, `console-server`, `console-web`, `deploy/*`,
   `.github/workflows/*`) for exact class names, method signatures, and hot
   paths.
2. **Audit project state, existing ADRs & formats**: read `PROJECT_STATE.md`
   first for live version/baseline/latest ADR number (e.g. `ADR-0402` as of
   `v7.2.1`), then inspect `docs/adr/` and `docs/benchmark/` so the new design
   aligns with locked decisions (`ADR-0350` durability/`ENOSPC`, `ADR-0386`
   Safe-TS external consistency, `ADR-0387` `TKCL v1` & S3 PITR,
   `ADR-0394`–`ADR-0402`).
3. **Surface hidden constraints**: document lock ordering, `DirectByteBuffer`
   ownership boundaries, virtual thread pinning risks, legacy format readers,
   and pre-existing test contracts that constrain the design.

## Step 2: Enforce Global Redlines

Every ADR must explicitly verify compliance with all project redlines:

- **Zero consistency compromise**: must preserve `jepsen-e2e`,
  `block-device-chaos`, `helm-cluster-pitr-kind-e2e`, `ChaosValidationTest`,
  and `ADR-0350` durability/`ENOSPC` Fail-Closed semantics (strict
  WAL-before-Apply).
- **Zero format breakage**: existing SSTable v1, WAL, `TKCL v1`, and S3 PITR
  archives must remain readable across upgrades; any new on-disk/wire format
  must carry an explicit version field, opt-in/rollback toggle, and golden v1
  cross-version compatibility test.
- **Dependency & security hygiene**: zero new heavy third-party JARs in
  `tiering-storage`; must pass **SpotBugs High (`0 bugs`)**, **Trivy 0-CVE**,
  and `kernel-coverage-gate` (remove dead classes replaced by refactors).
- **Runtime safety**: zero `DirectByteBuffer` ownership escape (`P0-10` zero
  UAF); zero `jdk.VirtualThreadPinned` regressions on hot paths.

### Subsystem-Specific ADR Checklist (On-Demand)

Consult only the rows matching subsystems touched by the current Wave:

- **Multi-Key / Cross-Shard Operations (`RENAME`, `MULTI/EXEC`, etc.)**:
  acquire locks in a single canonical ascending key/stripe order to prevent
  deadlocks, and preserve TTLs plus cross-type invariants.
- **Hot/Cold Storage RMW & Cluster Replication (`SET NX|XX|GET`, `SADD`,
  `RENAME`, etc.)**: execute atomically under a single `L3(keyLock)`, never
  re-enter `L3` while holding `L4`/`L5`, preserve `TK\x00` string isolation,
  and wire every new atomic write into `ReplicatedStorageEngine` (Raft
  `AtomicOp`).
- **Iterators & Cursors (`SCAN`, `HSCAN`, `SSCAN`, `ZSCAN`)**: align cursor
  progression with `StorageIterator` via unsigned lexicographical order
  (`Arrays.compareUnsigned`), forbid full-DB key snapshots, and bound `COUNT`
  plus glob/regex complexity.
- **Netty I/O & Async Fan-Out (Backpressure, `Pub/Sub`, `BLPOP`)**: coalesce
  EventLoop wakeups with an `AtomicBoolean`, couple `isWritable()` /
  `channelWritabilityChanged` with hard output-buffer limits, pre-compile
  pattern matchers on subscribe, and cancel blocking waits immediately on
  disconnect.
- **Protocol/Codec Bounds & Failure Observability**: validate remaining payload
  bytes and upper limits before allocating arrays/collections, keep
  `jdk.VirtualThreadPinned = 0`, and emit rate-limited `ERROR` logs for
  disk/WAL `IOException` strictly outside `L5a`/`L5b` locks with metrics
  exposed.

## Step 3: Required ADR Structure

Draft `docs/adr/ADR-<next>-<slug>.md` (next sequential number after the highest
existing file in `docs/adr/`) with these mandatory sections:

1. **Context & Verified Baseline**: exact bottleneck backed by source paths and
   measured baseline metrics (from `docs/benchmark/` or fresh measurement—no
   guesswork).
2. **Non-goals**: explicitly enumerate adjacent modules, subsystems, or
   cleanup/refactors that are strictly out of scope for this Wave/patch—no
   unapproved drive-by edits or scope creep.
3. **Invariants**: explicitly enumerate system invariants that MUST NEVER be
   broken—such as WAL durability & WAL-before-Apply semantics, MVCC snapshot
   visibility, acyclic lock ordering (`L1 -> L1.5 -> L2 -> L3 -> L4 -> L5a ->
   L5b`), `P0-10` off-heap `DirectByteBuffer` zero-UAF safety, format
   compatibility, and **strictly forbidding weakening or deleting existing test
   assertions to force green builds**.
4. **Design Options & Trade-offs**: compare 2–3 concrete options in a compact
   table (complexity, risk, expected gain, compatibility) and justify the
   recommended option.
5. **Detailed Design & Data/Wire Format**: exact classes, byte layouts (if any),
   lock/memory ordering model, and failure/recovery paths.
6. **Kill Switch & Rollback Plan**: feature flag / config toggle (CLI, ENV,
   system property, default value, and safe fallback behavior).
7. **Falsification Test Plan**: concrete tests designed to *break* the
   implementation—concurrency races, crash/`ENOSPC`/`EROFS` injection,
   corrupted/incompressible payloads, and legacy v1 golden-file compatibility.
   - **Differential / Property-Based Testing Requirement**: whenever a change
     touches storage state machines, hot/cold tiering demotion, WAL/snapshot
     recovery, transaction routing, or RESP/RPC protocol parsing, the plan MUST
     evaluate and prioritize adding randomized operation-sequence tests
     cross-checked against an in-memory reference model or real Redis.
8. **Quantified Go/No-Go Gate & Validation Commands**:
   - Explicit target metrics (throughput, P50/P99, allocation/memory, `err=0`)
     verified via the `wsl-ab-jfr-bench` skill before merging into `develop`;
   - Local WSL2 verification:
     `mvn -B -pl <module> -Dsurefire.excludedGroups=benchmark test spotbugs:check`;
   - Dual-cloud automated gate: routine unit tests run locally in WSL2; before
     declaring any Batch/Wave ready to merge into `develop`, if
     `.env.cloud-test.local` is present locally,
     `./scripts/cloud-gate.sh --quick` must pass all green (gracefully skipped
     with exit 0 when `.env.cloud-test.local` is absent so OSS contributors and
     GitHub CI are unaffected); before releases or performance waves, also run
     `./scripts/cloud-gate.sh --bench` (~10 min dual-cloud benchmark suite with
     automatic delta comparison against the `v7.2.1` baseline);
   - Remote Linux CI: **26/26 green** on `develop` (specifically verifying
     `jepsen-e2e`, `block-device-chaos`, `helm-cluster-pitr-kind-e2e`,
     `spotbugs-high`, `kernel-coverage-gate`).

## Post-Gate Cloud Mine-Sweeping (L2/L3 Waves Only, Optional for Docs/Minor Fixes)

After `cloud-gate.sh` passes and before reporting ready-to-merge, run **2–3 short adversarial/boundary probes** on the cloud hosts (via `.env.cloud-test.local`) targeting the *blind spots of the newly written code*—never repeating checks already covered by `cloud-gate.sh`:

- **Scope & Budget**: Max 3 probes, `<= 3 min` each (`<= 10 min` total), isolated under `/tmp/tiering-exp-*` with strict `trap` cleanup (`leftover_procs=0, leftover_dirs=0, leftover_mounts=0`).
- **Examples of High-Value Probes**: Crash (`kill -9`) mid-compaction or mid-lazy-startup, concurrent hot/cold RMW + eviction + compaction races, extreme payload/tombstone/cgroup boundary pressure, JFR / `smaps_rollup` / `iostat` anomaly checks.
- **Outcome Loop**:
  - If a real bug or performance cliff is exposed: convert it into a permanent `Red -> Green` unit/falsification test, fix it cleanly, and re-verify gates.
  - If all probes hold: include a concise summary (probe hypothesis + raw cloud metrics + pass/fail) in the final handoff report.
- **Hard Guardrails**: Never commit IPs/SSH aliases/keys/scratch scripts; keep working tree spotless before reporting.

## Output Format

Present:
1. Codebase discovery summary (exact files & hidden risks found),
2. Any open trade-offs requiring user decision (numbered options with a
   recommended choice),
3. The ADR draft path (`docs/adr/ADR-xxxx-*.md`) and proposed Wave commit plan.

Wait for explicit user approval before switching branches and editing
implementation code.
