# Tiering-KV Project State（单一动态状态源）

> 本文档为全仓唯一的动态状态事实表（工具无关，受 `scripts/version-check.sh` 自动校验）。
> 变更流程与权限边界见 [CONTRIBUTING.md](CONTRIBUTING.md)；AI 执行规程见 `.agents/skills/`。

## 1. 版本、分支与定位基线

| 项 | 当前状态 |
| :--- | :--- |
| **当前正式版本** | **`v7.2.1`**（`7.2.1`，发布于 2026-12-15；详见 [v7.2.1-release-notes.md](docs/release/v7.2.1-release-notes.md)） |
| **产品定位** | 轻量级低内存冷热分层 KV（`1C1G / 1C2G / 2C4G / 512Mi–1Gi Pod` 稳扛 `5–10×` 冷数据） |
| **活跃分支** | `main`（生产发布）、`develop`（日常集成）、`release/6.9`（JDK 21 长期维护分支） |
| **运行时与核心底座** | **JDK 25 LTS**（`maven.compiler.release=25`）· **Spring Boot 4.2.0**（Spring Framework 7.1.0 / Jackson 3.1.8）· **Netty 4.1.137.Final**（`io_uring 0.0.26.Final`）· **fabric8 6.13.4** |
| **最新 ADR 编号** | **`ADR-0407`**（下一顺延编号：`ADR-0408`，目录 [docs/adr/](docs/adr/)） |
| **兼容与依赖红线** | `tiering-storage` 零新增重型第三方依赖；100% 向前兼容 v1/v2 SSTable、`TKCL v1`、`txn-meta.log` v1/v2、`TKVS v2` 与 S3 PITR |

## 2. 最近验证与云端长稳基线

- **远端 Linux CI（`develop`）**：**26/26 全绿**（`build` 1/1、`test` 16/16 含 `kernel-coverage-gate` / `spotbugs-high` / `security-scan` Trivy 0-CVE 零例外 / `multiarch-build-check`、`transaction-e2e` 9/9 含 `jepsen-e2e` / `block-device-chaos` / `helm-cluster-pitr-kind-e2e`）。
- **正式发布门禁（`v7.2.1` `release.yml`）**：**5/5 全绿**（Benchmark + Trivy 零例外 + 4 套 `linux/amd64, linux/arm64` GHCR 镜像 + `oci://ghcr.io/holylaw7/charts/tiering-kv:7.2.1` + CycloneDX 1.5 SBOM）。
- **本地内核回归（Innovation A `v7.3.2 / ADR-0407` 待审阅合入 `develop`）**：4 核心模块（`protocol/storage/server/cluster`）**`10,952` 项非基准单测 0 失败**（全仓仅按授权更新 `Wave10C:69` 单行）、`SpotBugs High = 0`、合并 `jacoco:check` 4/4 全达标（`LINE 87.62%`：`protocol 93.54%/84.54%`、`storage 85.84%/71.92%`、`server 85.32%/72.12%`、`cluster 90.58%/75.68%`）、`deploy/resolve-jvm-opts.sh` POSIX `dash` 6/6 全绿；双云 `./scripts/cloud-gate.sh --quick --stage=stage3` **9/9 全绿**（`essd_1c1g_short_limit` `3,702/s` / `P99 4.14 ms` / `peak_rss 700 MiB` / `oom=0`、`hdd_fsync_always_gc` `4,022.9/s` / `P99 13.32 ms`）；ESSD 零手动调参三档容器 `Swap=0` 全部 **0-OOM / 0 错误**（`512Mi` `7,504.9/s, P99 5.64ms, steady_rss 228.2M, frag 10.0%`；`1Gi` `8,864.8/s, P99 4.15ms, steady_rss 342.2M, frag 9.9%`；`2Gi` `6,848.1/s, P99 9.69ms, steady_rss 586.3M, frag 9.9%`）；战场 A 同 32M 跃升至 **`9,174.9/s (+51.4%)`、`P99 3.89 ms (-60.3%)`、`steady_rss 335.2M`（低 Kvrocks `-47.8M`）**，零调参 Autopilot `9,074.6/s`；战场 B2 同 32M 跃升至 **`biz 7,994.2/s (+36.0%) / scan 2,835.1/s`、`frag 9.6%`**，零调参 Autopilot **`biz 8,114.1/s (+38.0%) / P99 6.17 ms / disk 256.9M`（省盘 `>60%`）**；3 发 Post-Gate 云端排雷（含 `360Mi` 活体 cgroup v2 `BlockCache` 动态收缩 `128M->96M` + 16t 零 UAF）**3/3 PASS**；详见 [ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md)。
- **本地内核回归（Stage 3.5 `ADR-0406` 已合入 `develop @ 1f0d25ba`，远端 CI 26/26 全绿）**：4 核心模块（`protocol/storage/server/cluster`）**`10,938` 项非基准单测 0 失败**（**`0` 处既有单测修改**）、`SpotBugs High = 0`、合并 `jacoco:check` 4/4 全达标（`LINE 87.64%`：`protocol 93.54%/84.54%`、`storage 85.88%/72.24%`、`server 85.28%/72.15%`、`cluster 90.52%/75.59%`）；双云 `./scripts/cloud-gate.sh --quick --stage=stage3` **9/9 全绿**（`essd_1c1g_short_limit` `4,078/s` / `P99 4.14 ms` / `oom=0`、`hdd_fsync_always_gc` `4,109.2/s` / `P99 13.33 ms`）；ESSD 横向复赛 `P=1 SET 63.6K (P99 5.00 ms)`（`1.63×` Kvrocks）、`P=1 GET 79.7K (P99 0.76 ms)`（反超 Valkey 与 Kvrocks）、`P=16 GET 1.04M (P99 1.19 ms)`（`MemTable` 旁路 Hash 索引决策门正式关闭不实施），战场 A `6,061/s (+25.1%)`、战场 B2 `biz 5,880/s (+59.1%)`、`Pss_File 24 MiB`、磁盘较 Kvrocks 省 `48–50%`；`1C1G (mem=64M)` RSS 由 `287.9 MiB` 降至 `226.7 MiB (-61.2 MiB)`、`CacheKey` `109,982 -> 0`、5 轮覆写 `batch16_p99 -61.1%`；3 项 Post-Gate 云端对抗排雷 `3/3 PASS`；详见 [ADR-0406](docs/adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md)。
- **本地内核回归（Stage 3 `ADR-0405` 收口）**：4 核心模块（`protocol/storage/server/cluster`）**`10,926` 项非基准单测 0 失败**、`SpotBugs High = 0`、合并 `jacoco:check` 4/4 全达标（`LINE 87.73%`：`protocol 93.40%/84.54%`、`storage 85.90%/72.23%`、`server 82.66%/72.14%`、`cluster 90.07%/75.69%`）、`Wave11D` 50 轮连跑 `50/50 PASS`；双云 `./scripts/cloud-gate.sh --quick --stage=stage3` 连续 3 次 **9/9 全绿**（`essd_1c1g_short_limit` 中位 `4,957 ops/s` / `P99 3.33 ms` / `RSS 604 MiB` / `oom=0`），`essd_1c1g_cold_stress` 吞吐 `+173.5%`（`9,095/s`）、RSS `-40.3%`（`333.5 MiB`）、P99 `-87.5%`（`4.55 ms`），`1C1G --profile=compact` 峰值 RSS `330.6–349.5 MiB`（远低于 `550 MiB` 门控线，正式判定免做 Slab `MemTable`），3 项 Post-Gate 云端对抗排雷 `3/3 PASS`；详见 [v7.3.0-stage3-report.md](docs/benchmark/v7.3.0-stage3-report.md)。
- **4 轮云端长稳压测全部 `SOAK_TEST_PASSED`**（合计 74h、54.58 亿 ops、46 次 `kill -9`，0 errors / 0 corruptions / 0 堆外泄漏；归档于 [docs/benchmark/v7.2.1/](docs/benchmark/v7.2.1/) 报告 `01`–`14`）：2C4G 云 HDD 24h (`1.28B ops`, `14.8K/s`, `direct 26 MiB`) & 24h `kill -9` (`1.15B ops`, `46/46 CRASH_VERIFY OK`)；4C8G ESSD 2h (`325M`, `45.1K/s`, `P99 0.34–0.68ms`) & 24h 500k (`2.70B`, `31.3K/s`, 静态 20 MB/s 限速阻塞 `51.18%` 触发 `300ms` stall 与 `3,802 MiB` 尖刺)。
- **核心诊断、对标与故障/安全 POC 基线（`03`–`14`）**：ZGC 默认底噪 `~690 MiB` 致 `1C1G` 在 `cold=363 MiB` 撞页缓存悬崖（`-94%` / P99 `150×`），`MALLOC_ARENA_MAX=2 + G1GC` 降至 `326 MiB`（空载 `103 MiB`）；`817 MiB` 冷启动 `9.36s / 1,738 MiB`；`fsync=ALWAYS` ESSD `14.5K/s`；`2C2G` 300MiB 90/10+扫描反超 Kvrocks（`4,007 vs 3,817 ops/s`，P99 `10.02 vs 11.17ms`，`Pss_Anon 255 vs 256.1 MiB`），JSON LZ4 `4.62×` 省盘 `74.9%`，冷层红队 `21/21 PASS`；`WAF 4.22×`、90% 删滞留 `50.7 MiB`、SST 位翻转 Fail-Stop、WAL 尾截断无损、`VirtualThreadPinned=0`、`MULTI/EXEC` 零死锁、`SIGTERM 100.2ms` 零丢数、二进制安全 `27/27`；已复现 16 慢消费者 3s RSS `+753 MiB`、`HELLO 3`/`SUBSCRIBE` 协议 Bug、`ACL`/`BLPOP`/`MGET`/`SETRANGE` 安全 POC、`SET NX PX`/`SELECT 0`/`ZSCAN` 缺口与 `ENOSPC` 缺日志。

## 3. 核心性能水位（`v7.2.x` 同机 WSL2 `ext4` 3 轮中位）

| 场景 | 当前中位吞吐 | 关键延迟 / 分配特征 | 依据报告 |
| :--- | :---: | :--- | :--- |
| 单机热读 `SA_HOT_GET (c=64, P=16)` | **`6.35M ops/s`** | P50 `0.111 ms`，`P=1` `14 µs`，分配 `-82.2%`/op | [wave11c](docs/benchmark/v7.2.0-wave11c-report.md) |
| 单机冷读 `SA_COLD_GET_ZIPF (c=64, P=8)` | **`3.44M ops/s`** | P50 `0.090 ms`，冷层分配 `-99.8%`/op，冷盘 `-87.4%` | [wave11c](docs/benchmark/v7.2.0-wave11c-report.md) |
| 集群读 `CL_GET (c=64, P=8)` | **`344.7K–462.8K ops/s`** | P99 `-75.7%`，网关分配 `-73.6%`，二进制安全 `TXN_GET` | [wave11a](docs/benchmark/v7.2.0-wave11a-report.md) |
| 集群写 `CL_MSET_2PC` / `CL_SET_1R` | **`4.51K` (`c=16`) / `25.3K` (`c=64`)** | 物理清零预分配 WAL，三节点 `fdatasync` `-59.5%~-69.1%` | [wave11b](docs/benchmark/v7.2.0-wave11b-report.md) |
| 后台限速 Compaction 期前台冷读 P99 | **`0.006 ms`**（`20 MB/s` 误差 `-3.1%`） | 3 阶段无锁合并，较旧持锁 `66.0 ms` 降 `-99.99%` | [wave11d](docs/benchmark/v7.2.0-wave11d-report.md) |

## 4. 七阶段 + 创新路线排期与双云门禁

- **`Stage 1 (v7.2.2 / ADR-0403)`**：✅ 已完成并合入 `develop`（Batch 1 单机持久化与冷热并发不变量）
- **`Stage 2 (v7.2.3 / ADR-0404)`**：✅ 已完成并合入 `develop`（Batch 2 抗 OOM 背压、协议/框架兼容与安全边界，远端 CI 26/26 全绿）
- **`Stage 3 (v7.3.0 / ADR-0405 公开发布线)`**：✅ 已完成并合入 `develop`（`pread` + FFM `posix_fadvise` + 懒加载 + 有界 `BlockCache` + 早期/STCS/墓碑占比 Compaction + 自适应限速 + `--profile=compact`；`1C1G` 突围成功，Slab `MemTable` `< 550 MiB` 决策门关闭不实施）
- **`Stage 3.5 (v7.3.1 / ADR-0406 内核深水区压榨)`**：✅ 已完成并合入 `develop @ 1f0d25ba`（远端 CI 26/26 全绿；`BlockCache` 抗扫描自锁根治 + `ColdReadDoorkeeper` + S3-FIFO 字节隔离 + 异步 `fadvise` + `WALShard` 无阻塞 `EVERY_SEC` + 纯 JDK MPSC `ShardQueue` + 扁平 `BlockIndex` + 原始键 `BlockCache` + `-Xms64m`；`MemTable` 旁路索引决策门关闭不实施）
- **`Innovation A (v7.3.2 / ADR-0407 cgroup Autopilot + 4 KiB 槽位对齐)`**：✅ 已完成全套本地门禁、双云 `cloud-gate` 9/9、三档容器（`512Mi / 1Gi / 2Gi`）零调参 0-OOM、战场 A/B2 复赛与 3 发排雷，待审阅后合入 `develop`（12 档 headroom 对齐 `DirectBufferPool` + `2 KiB` 双条装箱将 `BlockCache` 内部碎片率压至 `9.6%–10.0%` + 零 JNI `CgroupMemoryDetector` / `MemoryBudgetPlanner` / `CgroupMemoryAutopilot` + POSIX `resolve-jvm-opts.sh` 自动 `-Xmx` + `INFO` / `/metrics` 可观测性）
- **`Innovation B`**：Route 4（AI Agent / LLM 记忆 drop-in 适配）
- **`Stage 4 (v7.4.0)`**：Batch 3 Multi-Raft / 2PC / RPC 加固
- **`Stage 5 (v7.5.0)`**：分布式混沌线性一致性与 1PC / Async Commit / LeaseRead / Pipeline
- **`Stage 6 (v8.0)`**：深度 Leveled Compaction + Blob/KV 分离 + S3 归档 + Route 1
- **`Stage 7 (v9.0)`**：动态拓扑生产接线
- **双云自动化门禁**：常规单测在本地 WSL2 运行；每个 Batch / Wave 完成本地 CI 准备合入 `develop` 前，若存在 `.env.cloud-test.local`，必须跑通 `./scripts/cloud-gate.sh --quick` 全绿才允许宣告完成（缺失该文件时安全跳过 `exit 0`，零影响开源用户与 GitHub CI）；发版 / 性能波次加跑 `./scripts/cloud-gate.sh --bench`（约 10 分钟云端跑分套件，自动对照 `v7.2.1` 基线标涨跌）。
