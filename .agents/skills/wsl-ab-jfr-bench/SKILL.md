---
name: wsl-ab-jfr-bench
description: >-
  Use when running performance benchmarks, memory/allocation audits, or Go/No-Go
  evaluations for Tiering-KV on Windows + WSL2 Linux with OpenJDK 25, enforcing
  native ext4 execution, 3-round alternating A/B testing, and JDK 25 JFR
  profiling.
---

# WSL2 Native ext4 Alternating A/B Benchmark & JFR Profiling

## Mandatory Environment Guardrails

Before running any build, test, or benchmark for Tiering-KV on Windows + WSL2:

1. **WSL2 OpenJDK 25 + Native Linux `ext4` ONLY**:
   - Windows host Maven defaults to JDK 17 (`release 25` will fail). Run all
     Maven builds, tests, SpotBugs, and benchmarks inside WSL2 (`OpenJDK 25` +
     `Maven 3.9+`).
   - Edit source and run `git` in the Windows repo; `rsync` to WSL2 native
     `ext4` (e.g., `/var/tmp/tiering-kv-build` for builds and
     `/var/tmp/wave<id>-ab` for benchmark runs).
   - **NEVER** run disk, WAL, SSTable, `fdatasync`, or `O_DIRECT` benchmarks
     under `/mnt/*` (WSL2 `9p` pseudo-`O_DIRECT` trap) or `tmpfs`/`ramfs`.
2. **Process & Artifact Isolation**:
   - **Never run two Maven builds concurrently** in WSL2 (they collide on
     shared `/tmp/tiering-kv-jacoco.exec`).
   - When packaging `A` vs `B` via `git archive`, always let `git commit` finish
     **before** starting `git archive HEAD` (never run in parallel).
   - Never pass complex multi-line quoted bash/Python heredocs through Windows
     PowerShell `wsl.exe -e bash -lc`; write `.sh`/`.py` driver files first and
     normalize CRLF (`tr -d '\r'`) inside WSL2 before executing.
3. **Clean Baseline & `ext4` Writeback Hygiene**:
   - Confirm no stray Java/Docker benchmark processes compete for CPU/IO; record
     `uname -r`, `java -version`, filesystem (`df -T /var/tmp`), and exact git
     SHAs for `A` (baseline) and `B` (candidate).
   - Run `sync` between disk-heavy rounds/phases so Linux `ext4`
     `dirty_expire_centisecs=3000` (30 s) delayed writeback does not ambush a
     subsequent phase's `fdatasync` latency.
   - Any run with `errors > 0`, non-zero node `LOG_ERRORS`, timeouts, or OOM is
     invalid and must be investigated—never cherry-picked.

## Existing Repo Benchmark Scripts

Check existing scripts before writing ad-hoc harnesses:
- `scripts/benchmark.sh` — end-to-end throughput harness
- `scripts/benchmark-jmh.sh` — JMH microbenchmarks
- `scripts/cold-cache-bench.sh` — cold storage & `BlockCache` benchmark
- `scripts/reproducible-benchmark.sh` — reproducible multi-scenario suite

## Execution Protocol: 3-Round Alternating A/B

To eliminate thermal throttling, JIT variance, and OS page-cache drift,
**never** run `AAA` then `BBB`. Always run **3 alternating rounds**:

`A1 -> B1 -> A2 -> B2 -> A3 -> B3`

- Keep JVM flags (e.g., `-XX:+UseZGC -Xms256m -Xmx512m`), dataset sizes,
  warmup duration, and client concurrency strictly identical between `A` and
  `B`.
- Wipe and recreate each round's data directory under `/var/tmp/...` cleanly
  before starting nodes.
- Report all 3 rounds and the **median** (explain any host VHDX/IO outlier via
  JFR evidence rather than hiding it).

## Mandatory JDK 25 JFR Profiling

Attach JFR on round 3 for both `A3` and `B3`
(`-XX:StartFlightRecording=filename=...,settings=profile,dumponexit=true`,
stopping JVMs gracefully with `SIGTERM` so recordings dump cleanly), then
extract via `jfr summary` and `jfr print`:

1. **Allocation Pressure (JDK 25 event name!)**:
   - Inspect **`jdk.ObjectAllocationSample`** and sum `weight` bytes + top call
     sites.
   - **Do NOT rely on `jdk.ObjectAllocationInNewTLAB` or
     `jdk.ObjectAllocationOutsideTLAB`**—under JDK 25 `settings=profile` they
     emit 0 samples.
2. **Virtual Thread Pinning**: `jdk.VirtualThreadPinned` count (redline: **0**
   across all roles).
3. **CPU Hotspots**: top 5 frames from `jdk.ExecutionSample` comparing `A3` vs
   `B3`.
4. **Tail-Latency & GC Diagnostics**: inspect `jdk.FileForce` (captures
   `fdatasync` spikes `>= 10 ms`), `jdk.JavaMonitorEnter` (lock contention), and
   `jdk.GarbageCollection` / `VmRSS` when memory or latency anomalies appear.

## Standardized Go/No-Go Report & Cleanup

Archive the finalized report in `docs/benchmark/v<ver>-wave<id>-report.md`
(matching `docs/benchmark/v7.1.0-wave10{a,b,c}-report.md`) with:

1. **Environment Header**: kernel, OpenJDK 25 version, native `ext4` mount,
   exact `A` vs `B` commit SHAs, and topology/JVM flags.
2. **3-Round Alternating A/B Table** (all 3 rounds + median): `ops/s`,
   `P50`/`P99`/`P99.9`, memory/off-heap bytes, `errors = 0`, delta (`%` / `×`),
   and Go/No-Go gate pass/fail.
3. **JFR Comparison (`A3` vs `B3`)**: `jdk.ObjectAllocationSample` total &
   subsystem weights, `jdk.VirtualThreadPinned`, and top CPU/lock deltas.
4. **Cleanup & Verdict**: remove `/var/tmp/wave<id>-ab` scratch directories
   after extracting results, verify SpotBugs High (`0 bugs`) + full non-benchmark
   unit tests, and state a clear **GO** / **NO-GO** / **NEEDS FIX** verdict.
