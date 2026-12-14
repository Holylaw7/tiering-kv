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
2. **Audit existing ADRs & formats**: check `docs/adr/` (latest sequential
   number, e.g. `ADR-0396` as of Wave 10C) and `docs/benchmark/` so the new
   design aligns with locked decisions (`ADR-0350` durability/`ENOSPC`,
   `ADR-0386` Safe-TS external consistency, `ADR-0387` `TKCL v1` & S3 PITR,
   `ADR-0394`/`ADR-0395`/`ADR-0396`).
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

## Step 3: Required ADR Structure

Draft `docs/adr/ADR-<next>-<slug>.md` (next sequential number after the highest
existing file in `docs/adr/`) with these mandatory sections:

1. **Context & Verified Baseline**: exact bottleneck backed by source paths and
   measured baseline metrics (from `docs/benchmark/` or fresh measurement—no
   guesswork).
2. **Design Options & Trade-offs**: compare 2–3 concrete options in a compact
   table (complexity, risk, expected gain, compatibility) and justify the
   recommended option.
3. **Detailed Design & Data/Wire Format**: exact classes, byte layouts (if any),
   lock/memory ordering model, and failure/recovery paths.
4. **Kill Switch & Rollback Plan**: feature flag / config toggle (CLI, ENV,
   system property, default value, and safe fallback behavior).
5. **Falsification Test Plan**: concrete tests designed to *break* the
   implementation—concurrency races, crash/`ENOSPC`/`EROFS` injection,
   corrupted/incompressible payloads, and legacy v1 golden-file compatibility.
6. **Quantified Go/No-Go Gate & Validation Commands**:
   - Explicit target metrics (throughput, P50/P99, allocation/memory, `err=0`)
     verified via the `wsl-ab-jfr-bench` skill before merging into `develop`;
   - Local WSL2 verification:
     `mvn -B -pl <module> -Dsurefire.excludedGroups=benchmark test spotbugs:check`;
   - Remote Linux CI: **26/26 green** on `develop` (specifically verifying
     `jepsen-e2e`, `block-device-chaos`, `helm-cluster-pitr-kind-e2e`,
     `spotbugs-high`, `kernel-coverage-gate`).

## Output Format

Present:
1. Codebase discovery summary (exact files & hidden risks found),
2. Any open trade-offs requiring user decision (numbered options with a
   recommended choice),
3. The ADR draft path (`docs/adr/ADR-xxxx-*.md`) and proposed Wave commit plan.

Wait for explicit user approval before switching branches and editing
implementation code.
