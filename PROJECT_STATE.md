# Tiering-KV Project State（单一动态状态源）

> 本文档为全仓唯一的动态状态事实表（工具无关，受 `scripts/version-check.sh` 自动校验）。
> 变更流程与权限边界见 [CONTRIBUTING.md](CONTRIBUTING.md)；AI 执行规程见 `.agents/skills/`。

## 1. 版本与分支基线

| 项 | 当前状态 |
| :--- | :--- |
| **当前正式版本** | **`v7.2.1`**（`7.2.1`，发布于 2026-12-15；详见 [v7.2.1-release-notes.md](docs/release/v7.2.1-release-notes.md)） |
| **活跃分支** | `main`（生产发布）、`develop`（日常集成）、`release/6.9`（JDK 21 长期维护分支） |
| **运行时与核心底座** | **JDK 25 LTS**（`maven.compiler.release=25`）· **Spring Boot 4.2.0**（Spring Framework 7.1.0 / Jackson 3.1.8）· **Netty 4.1.137.Final**（`io_uring 0.0.26.Final`）· **fabric8 6.13.4** |
| **最新 ADR 编号** | **`ADR-0402`**（下一顺延编号：`ADR-0403`，目录 [docs/adr/](docs/adr/)） |
| **兼容与依赖红线** | `tiering-storage` 零新增重型第三方依赖；100% 向前兼容 v1/v2 SSTable、`TKCL v1`、`txn-meta.log` v1/v2、`TKVS v2` 与 S3 PITR |

## 2. 最近验证与门禁状态

- **远端 Linux CI（`develop`）**：**26/26 全绿**（`build` 1/1、`test` 16/16 含 `kernel-coverage-gate` / `spotbugs-high` / `security-scan` Trivy 0-CVE 零例外 / `multiarch-build-check`、`transaction-e2e` 9/9 含 `jepsen-e2e` / `block-device-chaos` / `helm-cluster-pitr-kind-e2e`）。
- **正式发布门禁（`v7.2.1` `release.yml`）**：**5/5 全绿**（Benchmark + Trivy 零例外 + 4 套 `linux/amd64, linux/arm64` GHCR 镜像 + `oci://ghcr.io/holylaw7/charts/tiering-kv:7.2.1` + CycloneDX 1.5 SBOM）。
- **本地内核回归**：4 核心模块（`protocol/storage/server/cluster`）**`10,859` 项非基准单测 0 失败**、`SpotBugs High = 0`、`JaCoCo 4/4` 达标。
- **低配慢盘 Linux VPS 长稳态浸泡（`scripts/vps-soak-test.sh`）**：
  - `v7.2.0` 38 分钟实盘巡检暴露单机 `WALManager.checkpoint()` 未裁剪旧封闭段隐患，已由 **`v7.2.1`** 根治（含 `cold.flushPending()` 持久边界、`ADR-0377` 归档守卫与并发快照 `WalSegmentPin`）；
  - `v7.2.1` 新一轮 **24h 浸泡进行中**：运行 `15.5m` 抽检达 `14.15M ops`、`0` 错误、`0` 损坏、`P99 = 1.45–3.13 ms`、`jvm_direct_bytes` 稳定 `26.7 MiB`，滚至 `000091.log` 后分片仅留 2 段、总 WAL 收敛至 `~106 MiB`（`df` 稳态 8%）。

## 3. 核心性能水位（`v7.2.x` 同机 WSL2 `ext4` 3 轮中位）

| 场景 | 当前中位吞吐 | 关键延迟 / 分配特征 | 依据报告 |
| :--- | :---: | :--- | :--- |
| 单机热读 `SA_HOT_GET (c=64, P=16)` | **`6.35M ops/s`** | P50 `0.111 ms`，`P=1` `14 µs`，分配 `-82.2%`/op | [wave11c](docs/benchmark/v7.2.0-wave11c-report.md) |
| 单机冷读 `SA_COLD_GET_ZIPF (c=64, P=8)` | **`3.44M ops/s`** | P50 `0.090 ms`，冷层分配 `-99.8%`/op，冷盘 `-87.4%` | [wave11c](docs/benchmark/v7.2.0-wave11c-report.md) |
| 集群读 `CL_GET (c=64, P=8)` | **`344.7K–462.8K ops/s`** | P99 `-75.7%`，网关分配 `-73.6%`，二进制安全 `TXN_GET` | [wave11a](docs/benchmark/v7.2.0-wave11a-report.md) |
| 集群写 `CL_MSET_2PC` / `CL_SET_1R` | **`4.51K` (`c=16`) / `25.3K` (`c=64`)** | 物理清零预分配 WAL，三节点 `fdatasync` `-59.5%~-69.1%` | [wave11b](docs/benchmark/v7.2.0-wave11b-report.md) |
| 后台限速 Compaction 期前台冷读 P99 | **`0.006 ms`**（`20 MB/s` 误差 `-3.1%`） | 3 阶段无锁合并，较旧持锁 `66.0 ms` 降 **`-99.99%`** | [wave11d](docs/benchmark/v7.2.0-wave11d-report.md) |

## 4. 未闭环风险与下一阶段聚焦

- **待收口验证**：收集 `v7.2.1` 低配慢盘 Linux VPS 完整 **24h 浸泡终验报告**（确认长周期 RSS、堆外内存、WAL 与冷盘稳态零漂移，以及重启一致性复核）。
- **持续工程质量**：按 `wave-adr-kickoff` 对存储状态机、冷热降级、WAL/快照恢复、事务路由与协议解析优先补充「随机操作序列 vs 内存参考模型 / 真 Redis」差分属性测试（Differential / Property-Based Testing）。
- **下阶段演进边界（待 ADR 评审拍板）**：单机与当前集群架构性能已接近物理下限，下一代大演进方向（如 `v8.0` Multi-Raft 自动 Split/Merge/PD 调度）在人工审批新 ADR 前保持冻结，不做无依据预先重构。
