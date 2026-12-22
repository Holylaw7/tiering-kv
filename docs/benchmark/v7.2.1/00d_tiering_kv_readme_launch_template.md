# Tiering-KV 对外发布版 README 写作框架与模板（借鉴 Ledger 高转化结构）

- **文档编号**：`00d-tiering-kv-readme-launch-template.md`
- **适用时机**：Stage 3（Low-Footprint `1C1G` 容器认证 + 自适应限速）及 Phase A（Autopilot + S3-FIFO）收口、准备正式发版推广时启用。
- **核心设计逻辑（借鉴 `Ledger` 高 Star 结构）**：
  1. **首屏 10 秒定生死**：一句话定位 + 4 格大字量化战绩卡片 + 1 张一眼看懂的架构图，严禁一上来堆砌 30 行功能清单。
  2. **机制先行，数据佐证**：用 3 条编号核心机制讲清“凭什么你能做到”，每条紧跟实测证据。
  3. **同口径对比表 + 可复现命令**：直接拉同赛道竞品（Valkey / Apache Kvrocks）在同硬件容器里同台对比，并附上“欢迎自己跑一遍证伪”的一键脚本。
  4. **诚实划清边界**：明确标出已验证范围与 `Experimental` 特性，赢得硬核工程师信任。

## 完整中英文 README 落地模板（带占位符标注）

以下内容在 Stage 3 验收完成后，将 `[待填入]` 替换为真实实测数据即可直接覆盖仓库根目录 `README.md`（建议同步维护英文 `README.md` 与中文 `README_ZH.md`）。

---

```markdown
# Tiering-KV: Zero-Config, Low-Footprint Tiered KV Store for Redis Clients

> **Keep hot keys in RAM, spill cold data to disk — 5–10× capacity on a 1Gi container, zero JNI.**

[![Release](https://img.shields.io/github/v/release/Holylaw7/tiering-kv)](https://github.com/Holylaw7/tiering-kv/releases)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-25_LTS-orange.svg)](https://adoptium.net/)
[![Docker](https://img.shields.io/badge/GHCR-Multi--Arch-2496ED.svg)](https://github.com/Holylaw7/tiering-kv/pkgs/container/tiering-kv)
[![CI](https://img.shields.io/github/actions/workflow/status/Holylaw7/tiering-kv/ci.yml?label=CI)](https://github.com/Holylaw7/tiering-kv/actions)

[English](README.md) | [简体中文](README_ZH.md)

**Tiering-KV** is a single-JAR (`7.6 MB`), pure Java 25, Redis-compatible (`RESP2/RESP3`) tiered key-value store engineered for memory-constrained cloud VMs (`1C2G` / `2C4G`) and small Kubernetes pods (`512Mi–1Gi`). Connect any existing Redis client (`redis-py`, `Jedis`, `Lettuce`, `go-redis`, `ioredis`) with zero code changes.

| **1.28B ops / 24h** | **[待 02 号报告填入]× `kill -9`** | **[待 Stage 3 填入] MiB RSS** | **7.6 MB Single JAR** |
| :---: | :---: | :---: | :---: |
| `0` errors & `0` corruptions on 2C4G cloud HDD (`v7.2.1`) | Periodic hard-kill crash recovery, `0` data loss | Serving `[待填入] GiB` cold data inside a `1Gi` Docker cap | Pure Java 25 LTS, zero JNI, Linux / macOS / Windows |

<!-- 放 1 张高清架构总览图（热层 Slab MemTable → 冷层 SSTable pread + BlockCache → cgroup Autopilot 控制环） -->
<p align="center">
  <img src="docs/assets/architecture-overview.png" width="92%" alt="Tiering-KV Architecture Overview"/>
</p>

## Why Tiering-KV?

Pure in-memory stores (Redis / Valkey) hit an expensive RAM wall once datasets grow to 5–100 GB, while C++ LSM alternatives (RocksDB / Kvrocks) require native builds and dozens of fragile tuning knobs (`write_buffer_size`, `block_cache`, `level0_trigger`, `rate_limiter`).

**Tiering-KV** combines three architectural choices to stay fast, tiny, and predictable:

1. **Decoupled Hot-Cold Storage (`pread` + Bounded `BlockCache` + Slab `MemTable`)**:  
   Active working sets stay in a compact Slab-backed `MemTable` for sub-millisecond reads, while colder data flushes asynchronously to immutable SSTables on disk. By defaulting to bounded `pread` I/O instead of unbounded full-file `mmap`, RSS stays flat under container cgroup limits even when cold data reaches **2×–5× container RAM** (`[待 Stage 3 填入]` MiB steady RSS, `< +100 MiB` compaction delta).

2. **Zero-Config cgroup Autopilot & S3-FIFO Eviction**:  
   Instead of forcing operators to tune 50+ LSM parameters, Tiering-KV reads container `cgroup` memory limits at startup and runs a closed-loop controller that dynamically balances `MemTable` vs. `BlockCache` budgets alongside an **Adaptive AIMD Compaction Rate Limiter** (eliminating `300 ms` write stalls under bursty writes) and **S3-FIFO** scan-resistant eviction.

3. **Battle-Tested Durability (`WAL` + `Checkpoint` + Crash-Recovery Soak)**:  
   Every durability fix is gated by `Red → Green` falsification tests and verified under multi-hour real cloud-disk soak suites: `1,280,446,395` steady-state ops over 24h on 2C4G cloud HDD (`direct=26 MiB` flat, `0` leaks) and `[待 02 号报告填入]` consecutive `kill -9` crash-recovery cycles with `0` corruptions.

## 30-Second Quickstart

**Option 1 — Docker (Recommended)**

```bash
docker run -d --name tiering-kv \
  --cpus=1 --memory=1g \
  -p 6379:6379 \
  -v $(pwd)/data:/data \
  ghcr.io/holylaw7/tiering-kv:[版本号] --profile=compact
```

**Option 2 — Single JAR (Requires Java 25)**

```bash
java -jar tiering-server-[版本号]-shaded.jar --data-dir ./data --profile=compact
```

**Connect with any Redis client**

```python
import redis

r = redis.Redis(host="127.0.0.1", port=6379, decode_responses=True)
r.set("agent:session:42", "active-context", ex=3600)
print(r.get("agent:session:42"))
```

## Benchmarks (Unified Hardware & Container Limits)

All numbers below are measured on the **exact same cloud VM (`4C8G + ESSD Entry`)** inside identical Docker resource limits (`--cpus=2 --memory=2g --memory-swap=2g`, `2 KB` values, `75% GET / 20% SET / 5% DEL`, `fsync=EVERY_SEC`). Version: `Tiering-KV [版本号]`.

| Metric | Valkey `[版本]` | Apache Kvrocks `[版本]` | Tiering-KV `[版本号]` |
| :--- | :---: | :---: | :---: |
| **Max Dataset in `2Gi` Container** | `[待 06 号报告填入]` | `[待 06 号报告填入]` | **`[待 06 号报告填入]`** |
| **Steady Throughput (`ops/s`)** | `[待填入]` | `[待填入]` | `[待填入]` |
| **P99 Latency (`ms`)** | `[待填入]` | `[待填入]` | `[待填入]` |
| **Peak Process RSS (`MiB`)** | `[待填入]` | `[待填入]` | **`[待填入]`** |
| **OOMKill under 3 GiB Dataset** | `[待填入]` | `[待填入]` | **`0`** |

*(Historical WSL2 hot-path benchmarks — e.g., `6.35M ops/s` pipelined hot GET — are archived separately in `docs/benchmarks/` so local hardware numbers are never mixed with cloud container results.)*

## Reproduce Our Cloud Soak & Benchmarks

Don't trust benchmark tables — run the exact same scripts yourself:

```bash
# 1. 1C1G container low-footprint cold-tier test
./scripts/docker-1c1g-soak.sh

# 2. 24h cloud soak with periodic kill -9 crash recovery
./scripts/vps-soak-test.sh --duration 24h --crash-interval 30m --keys 200000 --value-bytes 2048
```

## Web Console & Kubernetes Support

- **Built-in Web Console** (`Vue 3 + Element Plus`): Real-time QPS/P99, hot vs. cold ratio, RSS watermark, SSTable count, and adaptive compaction rate. *(Screenshot: `docs/assets/console-dashboard.png`)*
- **Kubernetes Deployment**: Official OCI Helm Chart & `tiering-operator` for PVC-backed stateful deployments.

## Compatibility & Honest Scope

| Area | Status | Notes |
| :--- | :--- | :--- |
| **Standalone Tiered KV (`RESP2/3`)** | **Recommended** | String, Hash, List, Set, ZSet, Stream, TTL, Pub/Sub, ACL, BGSAVE/PITR |
| **AI Agent Memory Drop-in** | **Supported** | Tested against `[待 Phase B 填入框架清单]` |
| **Multi-Raft Cluster & 2PC** | **Experimental** | Under active chaos & linearizability hardening (Stage 4–5); do not use for critical multi-node transactions yet |
| **Lua Scripting (`EVAL`)** | **Not Planned** | Not supported in current roadmap |

## Documentation & Engineering Transparency

- [Current Project State](https://www.google.com/search?q=PROJECT_STATE.md)
- [Architecture Decision Records (400+ ADRs)](https://www.google.com/search?q=docs%2Fadr%2F)
- [Cloud Validation \& Benchmark Archive](https://www.google.com/search?q=docs%2Fvalidation%2F)
- [Contributing & Review Standards](CONTRIBUTING.md)
```

## 配套视觉素材准备清单（发版前补齐 2 张图即可）

1. **`docs/assets/architecture-overview.png`**：白底高清架构图，只画 4 个核心块（`RESP Clients` → `Slab MemTable + S3-FIFO` → `SSTable pread + BlockCache` → 底部横贯的 `Zero-Config cgroup Autopilot + Adaptive Compaction` 控制环），拒绝堆满几十个小模块框。
2. **`docs/assets/benchmark-1c1g-curve.png`**：用真实压测 CSV 画的一张双线对比折线图（横轴时间/数据量，纵轴 RSS 与 P99，展示 `v7.2.1` 3.2 GiB 尖刺 vs `v7.3.0` 平稳 `< 750 MiB`），这是技术社区转化率最高的“证据图”。
