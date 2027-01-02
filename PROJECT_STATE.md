# Tiering-KV Project State（单一动态状态源）

> 本文档为全仓唯一的动态状态事实表（工具无关，受 `scripts/version-check.sh` 自动校验）。
> 变更流程与权限边界见 [CONTRIBUTING.md](CONTRIBUTING.md)；AI 执行规程见 `.agents/skills/`。

## 1. 版本、分支与定位基线

| 项 | 当前状态 |
| :--- | :--- |
| **当前正式版本** | **`v7.4.0`**（`7.4.0`，发布于 2027-01-02；详见 [v7.4.0-release-notes.md](docs/release/v7.4.0-release-notes.md)） |
| **产品定位** | 纯 Java 25 LTS（`~7.9 MiB` 基础单 JAR、零 JNI）低内存冷热分层 KV（`512Mi–2Gi Pod` / `1C1G–2C4G` 云主机零调参稳扛数倍于内存的冷热数据），另提供可选单进程 AI Agent Memory 独立 shaded JAR（`tiering-agent-memory-7.4.0-shaded.jar`，默认基础镜像不打包）；`tiering-cluster` 明确维持 `Experimental`（非生产就绪） |
| **活跃分支** | `main`（生产发布，`v7.4.0`）、`develop`（日常集成）、`release/6.9`（JDK 21 长期维护分支） |
| **运行时与核心底座** | **JDK 25 LTS**（`maven.compiler.release=25`）· **Spring Boot 4.2.0**（Spring Framework 7.1.0 / Jackson 3.1.8 / `tomcat-embed 11.0.29`）· **Netty 4.1.137.Final**（`io_uring 0.0.26.Final`）· **fabric8 6.13.4** |
| **最新 ADR 编号** | **`ADR-0407`**（下一顺延编号：`ADR-0408`，目录 [docs/adr/](docs/adr/)） |
| **兼容与依赖红线** | `tiering-storage` 零新增重型第三方依赖；`.trivyignore = 0`；100% 向前兼容 v1/v2 SSTable、`TKCL v1`、`txn-meta.log` v1/v2、`TKVS v2` 与 S3 PITR |

## 2. 最近验证与云端长稳基线

- **AI Agent Memory 统一冷热记忆层、升级恢复门禁与发布闭环（`v7.4.0` Innovation B，PR #7 – PR #12）**：通过启动期 `ServerExtension` SPI 交付可选独立 `tiering-agent-memory-7.4.0-shaded.jar`（基础镜像与 `tiering-server` 保持纯净、默认 `enabled=false` 零 RESP 热路径开销），落地 K1 二进制编码 + `HAS_EXT_TLV`、Working 滑动 TTL、分桶 Episodic Stream、分段 HNSW/SQ8（`hnsw_sq8_rerank`/`hnsw_sq8`/`hnsw`/`exact`）、7 分类全局与按租户硬预算冷段驱逐（`COLD_EVICTED` + `include_cold=false`）、确定性 `consolidate`、无状态 `POST /mcp`（8 工具）与 `McpStdioBridge`，冻结 `v7.4.1` E1–E5 契约；同步合入安全不变量门禁（PR #8）、长稳态与并发基础加固（PR #9）、`console-web` `js-yaml` 高危通告 `GHSA-2xrw-5p2q-h55j` 修复（PR #11）、真实 `v7.3.5 → v7.4.0` G0–G6 双通道升级/回滚/PITR 门禁与 `release.yml` 全运行时 JAR 校验和/Release 资产交付闭环（PR #12）。真实 R1 紧凑档（`100k×384d`）与全量 R2（`1M×384d`，`Swap=0 MiB`）双臂均达 **11/11 全绿**（R2 `VmRSS peak -53.6% / steady -54.7%`、`index_resident -70.0%`、Hot GET `+8.3%`、`recall@10 = 1.0000`，详见 [v7.4.0-agent-memory-r1-r2-report.md](docs/benchmark/v7.4.0-agent-memory-r1-r2-report.md)）；全仓 7 模块 **16,052 项 Java 单测 + 5 项 Python 适配层单测 + 95 项前端 Vitest 全绿**、`7/7` JaCoCo（合计 LINE `87.81%` / BRANCH `72.95%`）与 `SpotBugs High = 0`、`OpenApiSnapshotTest` 0 漂移、`.trivyignore = 0`，`tiering-cluster` 零改动维持 `Experimental`。
- **运维可观测安全与边界加固热修复（`v7.3.5`，基于 `v7.3.4` 专项复查一次性清零 11 项安全/边界问题 + 2 处残余防护）**：收口 `DynamicLogLevelService` 串行锁/递增 `generation`/`closed` 标志与先调度后改级防 `DEBUG`/`TRACE` 残留；`DiagBundleService` 对 SlowLog 默认拒绝原始参数全遮盖 `<redacted>`、按完整行/记录/键值边界截断并如实汇报 `manifest.json` 截断原因、`try/finally` + `AuditService.recordStrict` 强制审计落盘；`HelloCommand`/`AuthCommand` 共享 1s CAS 限频与控制台登录限流/4xx WARN 降噪；`SensitiveValueRedactor` 与 `ConsoleJsonLinesEncoder` 升级 key-aware/JSON/引号/路径令牌脱敏，移除 `OpsLogQueryService` 整行扁平正则改用 `JsonNode` 字段级脱敏、`long` 分页防溢出与 `16 MiB` 原始扫描字节硬顶；`WALWriter` 慢 fsync 阈值缓存实现热路径零 `System.getProperty` 查找；`RequestCorrelationFilter` `MDC.put` 全包裹 `try/finally` 及编码器纯常量兜底行。全仓 6 模块 **15,955 项 Java 单测（净增 16 例）+ 95 项前端 Vitest 全绿**、`6/6` JaCoCo（`88.09%`）与 `SpotBugs High = 0`、`OpenApiSnapshotTest` 0 漂移、`tiering-cluster` 零改动维持 `Experimental`。
- **轻量运维日志骨架与全链路关联（`v7.3.4` Phase 1，PR #5 已合入 `develop @ 36b0cc47`，远端 CI 26/26 全绿）**：零三方 JSON/ELK 依赖落地统一 JSONL 编码器（`JsonLinesEncoder` / `ConsoleJsonLinesEncoder`）、凭据/URL 脱敏防注入与 50 MiB/7d/1 GiB 防爆盘滚动；贯通 `console-web` → `RequestCorrelationFilter` → `op_log.request_id` → `RespGateway` 全链路 `X-Request-Id` 关联与 4 大类 `OpsEventCode`（热路径零 `INFO`/零分配）；交付 `GET /api/v1/ops/logs`（`toRealPath()` 边界）、`POST /api/v1/ops/diag-bundle`（纯 JDK 脱敏 `.zip <= 10 MiB` + 审计）、`GET/PUT/DELETE /api/v1/ops/log-level`（`ADMIN` 专属、API Key 硬禁、TTL 自动回落）与 `OpsLogsView.vue`；落地 `JvmDualLedgerSnapshot` 堆内/堆外/GC/RSS 双账本透明化与 `deploy/resolve-jvm-opts.sh` 75% 容器预算 + G1GC/ZGC 分档预设；全仓 6 模块 **15,939 项 Java 单测 + 95 项前端 Vitest 全绿**、`6/6` JaCoCo 与 `SpotBugs High = 0`、`.trivyignore = 0`，同宿主机 A/B 对照验证零热路径退化；`tiering-cluster` 零改动维持 `Experimental`。
- **全仓安全与可靠性审计清零（`v7.3.3`，Wave 1–3 已合入 `develop @ 9799539f`，远端 CI 26/26 全绿）**：清零全部 **86 项**非集群审计发现（5 大收口面：单连接全链路字节预算、`CommandMetadata` 173 命令单一事实源与 64 条带 `PaddedStampedLock` `TxnBarrier`、存储/Manifest v3/Checkpoint v2/停机静默门、控制台认证/SSE/CSV/PITR/Nginx/SSRF 纵深防护、Operator `OperatorWriteGuard` fencing/单射命名/Helm/脚本严格门禁）；全仓 6 模块 **15,917 项 Java 单测 + 94 项前端 Vitest 全绿**、`6/6` JaCoCo 与 `SpotBugs High = 0`、`.trivyignore = 0`；双 VPS 热路径对比 `v7.3.2` 达成 **13/13 吞吐正提升（`+0.06%` 至 `+23.84%`）**；双云 `cloud-gate --quick` **9/9 全绿**（`essd_1c1g_short_limit` `5,644/s, P99 3.00ms, peak_rss 628MiB, oom=0`）；**`tiering-cluster` 核心协议代码零改动，维持 `Experimental`**（留作 Stage 4–5 专项清零）。
- **远端 Linux CI（`develop @ 36b0cc47`）**：**26/26 全绿**（`build` 1/1、`test` 16/16 含 `kernel-coverage-gate` / `spotbugs-high` / `security-scan` Trivy 0-CVE 零例外 / `container-image-scan` / `multiarch-build-check`、`transaction-e2e` 9/9 含 `jepsen-e2e` / `block-device-chaos` / `helm-cluster-pitr-kind-e2e` / `operator-kind-e2e`）。
- **正式发布门禁（`v7.2.1` `release.yml`）**：**5/5 全绿**（Benchmark + Trivy 零例外 + 4 套 `linux/amd64, linux/arm64` GHCR 镜像 + `oci://ghcr.io/holylaw7/charts/tiering-kv:7.2.1` + CycloneDX 1.5 SBOM）。
- **发版前稳定性收口与轻量边界加固（`develop @ 9c7bc81e`，基于 `17b9d0e1` 8h Soak）**：
  - **8 小时 `1C1G / Swap=0` 混合长跑 Soak（实测基线 `17b9d0e1`）**：`SOAK_TEST_PASSED`（`8.001h`、`280,187,821 ops`、均速 `9,728.1/s`、`P50 0.28ms / P99 1.46ms`、`15/15` 活体 `kill -9` 72 万次校验零丢零损零孤儿 `.sst`、四窗口 `VmRSS 423–438 MiB` 峰值 `544.7 MiB`、`Pss_File <= 25.0 MiB`、`FD 25→26`、`220 GiB` 覆写回收至 `1.22–1.32 GiB`、`ERROR=0 / WARN=0`）。
  - **4 项边界加固 + WAL 池对齐 + 前缀精准 `fadvise` + `CVE-2026-118028` 修复（合入 `develop @ 9c7bc81e`）**：4 核心模块 **`10,957` 项非基准单测 0 失败**（0 处既有单测修改）+ `console-server` `343` 项单测全绿、JaCoCo **4/4 全达标**（`protocol 93.54%/84.54%`、`storage 85.89%/72.08%`、`server 85.29%/72.08%`、`cluster 90.56%/75.67%`）、`SpotBugs High = 0`、`version-check OK`；ESSD `P16 SET` JFR `standard` `159.0K/s`（`P99 17.74→10.74ms`, 前台 `FileForce 24→0`）、`compact` `157.4K/s`（`P99.9 174.72→52.95ms`, `max 67.71ms`）；连续 3 轮双云 `cloud-gate --quick --stage=stage3` **`27/27` 全绿**（终版 `essd_1c1g_short_limit`: **`5,015/s, P99 3.21ms, peak_rss 634MiB, oom=0`**）；双云零残留；远端 CI **26/26 全绿**。
- **Innovation A（`v7.3.2 / ADR-0407`，已合入 `develop @ 17b9d0e1`，远端 CI 26/26 全绿）**：ESSD 零手动调参三档容器 `Swap=0` 全部 **0-OOM / 0 错误**（`512Mi` `7,504.9/s, P99 5.64ms, steady_rss 228.2M, frag 10.0%`；`1Gi` `8,864.8/s, P99 4.15ms, steady_rss 342.2M, frag 9.9%`；`2Gi` `6,848.1/s, P99 9.69ms, steady_rss 586.3M, frag 9.9%`）；战场 A 跃升至 **`9,174.9/s (+51.4%)`、`P99 3.89 ms (-60.3%)`、`steady_rss 335.2M`（低 Kvrocks `-47.8M`）**；战场 B2 零调参 Autopilot **`biz 8,114.1/s (+38.0%) / scan 2,768.3/s / P99 6.17 ms / disk 256.9M`（省盘 `>60%`）**；3 发 Post-Gate 云端排雷（含 `360Mi` 活体 cgroup v2 `BlockCache` 动态收缩 `128M→96M` + 16t 零 UAF）**3/3 PASS**；详见 [ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md)。
- **Stage 3.5（`v7.3.1 / ADR-0406`，已合入 `develop @ 1f0d25ba`，远端 CI 26/26 全绿）**：ESSD 横向复赛 `P=1 SET 63.6K (P99 5.00 ms)`（`1.63×` Kvrocks）、`P=1 GET 79.7K (P99 0.76 ms)`、`P=16 GET 1,038.3K (P99 1.19 ms)`（`MemTable` 旁路 Hash 索引决策门正式关闭不实施），`CacheKey` `109,982 → 0`，活堆对象 `-55.6%`，3 发 Post-Gate 排雷 `3/3 PASS`；详见 [ADR-0406](docs/adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md)。
- **Stage 3（`v7.3.0 / ADR-0405`，已合入 `develop @ 318ecd95`，远端 CI 26/26 全绿）**：`pread` + FFM `posix_fadvise` + 懒加载 + 有界 `BlockCache` + 早期/STCS/墓碑占比 Compaction + 自适应限速 + `--profile=compact`；`1C1G --profile=compact` 峰值 RSS `330.6–349.5 MiB`（`< 550 MiB` 门控线，免做 Slab `MemTable`），3 发排雷 `3/3 PASS`；详见 [v7.3.0-stage3-report.md](docs/benchmark/v7.3.0-stage3-report.md)。
- **历史 `v7.2.1` 74h 云端浸泡与 14 篇基线归档（[docs/benchmark/v7.2.1/](docs/benchmark/v7.2.1/) 报告 `01`–`14`）**：4 轮云端长稳压测全部 `SOAK_TEST_PASSED`（合计 74h、54.58 亿 ops、46 次 `kill -9`，0 errors / 0 corruptions / 0 堆外泄漏）。

## 3. 历史本机热路径基线（`v7.2.x` WSL2 `ext4` 3 轮中位，与云端容器实测分离归档）

| 场景 | 中位吞吐 | 关键延迟 / 分配特征 | 依据报告 |
| :--- | :---: | :--- | :--- |
| 单机热读 `SA_HOT_GET (c=64, P=16)` | **`6.35M ops/s`** | P50 `0.111 ms`，`P=1` `14 µs`，分配 `-82.2%`/op | [wave11c](docs/benchmark/v7.2.0-wave11c-report.md) |
| 单机冷读 `SA_COLD_GET_ZIPF (c=64, P=8)` | **`3.44M ops/s`** | P50 `0.090 ms`，冷层分配 `-99.8%`/op，冷盘 `-87.4%` | [wave11c](docs/benchmark/v7.2.0-wave11c-report.md) |
| 集群读 `CL_GET (c=64, P=8)` | **`344.7K–462.8K ops/s`** | P99 `-75.7%`，网关分配 `-73.6%`，二进制安全 `TXN_GET` | [wave11a](docs/benchmark/v7.2.0-wave11a-report.md) |
| 集群写 `CL_MSET_2PC` / `CL_SET_1R` | **`4.51K` (`c=16`) / `25.3K` (`c=64`)** | 物理清零预分配 WAL，三节点 `fdatasync` `-59.5%~-69.1%` | [wave11b](docs/benchmark/v7.2.0-wave11b-report.md) |
| 后台限速 Compaction 期前台冷读 P99 | **`0.006 ms`**（`20 MB/s` 误差 `-3.1%`） | 3 阶段无锁合并，较旧持锁 `66.0 ms` 降 `-99.99%` | [wave11d](docs/benchmark/v7.2.0-wave11d-report.md) |

## 4. 七阶段 + 创新路线排期与双云门禁

- **`Stage 1 (v7.2.2 / ADR-0403)`**：✅ 已完成并合入 `develop`（Batch 1 单机持久化与冷热并发不变量）
- **`Stage 2 (v7.2.3 / ADR-0404)`**：✅ 已完成并合入 `develop`（Batch 2 抗 OOM 背压、协议/框架兼容与安全边界，远端 CI 26/26 全绿）
- **`Stage 3 (v7.3.0 / ADR-0405 公开发布线)`**：✅ 已完成并合入 `develop @ 318ecd95`（远端 CI 26/26 全绿；Slab `MemTable` 决策门关闭不实施）
- **`Stage 3.5 (v7.3.1 / ADR-0406 内核深水区压榨)`**：✅ 已完成并合入 `develop @ 1f0d25ba`（远端 CI 26/26 全绿；`MemTable` 旁路索引决策门关闭不实施）
- **`Innovation A (v7.3.2 / ADR-0407 cgroup Autopilot + 4 KiB 槽位对齐)`**：✅ 已完成并合入 `develop @ 17b9d0e1`（远端 CI 26/26 全绿）
- **`Pre-GA 稳定性收口 & 边界加固`**：✅ 8h 混合 Soak（`17b9d0e1`）+ 4 项边界加固/前缀精准 `fadvise`/`CVE-2026-118028` 修复已合入 `develop @ 9c7bc81e`（3 轮 `cloud-gate 27/27` + 远端 CI **26/26 全绿**）
- **`Prompt 4（公开发布级 README 升级）` & `v7.3.2` 正式发版**：✅ 已完成公开发布级 [README.md](README.md)、统一升版至 `7.3.2` 并撰写 [v7.3.2-release-notes.md](docs/release/v7.3.2-release-notes.md)
- **`v7.3.3` 全仓非集群安全与可靠性专项清零（Wave 1–3）**：✅ 已清零全部 86 项非集群审计缺陷（5 大收口面 + `CommandMetadata` 不变量 + 对抗回归套件 + 双 VPS 13/13 吞吐正提升，15,917 Java 单测 + 94 前端单测 + 6/6 JaCoCo/SpotBugs + 远端 CI 26/26 全绿），`tiering-cluster` 维持 `Experimental` 留作 Stage 4–5 专项清零
- **`v7.3.4` 轻量运维日志骨架与 `X-Request-Id` 全链路关联（Phase 1）**：✅ 已交付统一 JSONL 日志契约/脱敏防注入/防爆盘滚动、`X-Request-Id` 前后端到审计与 KV 桥接全链路关联、`OpsEventCode` 4 大类事件骨架、运维日志检索/脱敏诊断包/TTL 动态调级 API 与 `OpsLogsView.vue`、JVM 堆内/堆外双账本与 75% 容器预算预设（15,939 Java 单测 + 95 前端单测 + 6/6 JaCoCo/SpotBugs + 远端 CI 26/26 全绿，零热路径退化）
- **`v7.3.5` 运维可观测安全与边界加固热修复**：✅ 一次性清零 `v7.3.4` 复查全部 11 项问题 + 2 处残余防护（动态调级串行锁与代际校验、SlowLog 默认拒绝脱敏、`HELLO AUTH`/控制台 4xx 1s CAS 限频、`JsonNode` 字段级脱敏、诊断包真实截断标记与完整边界裁剪、强一致导出审计、`long` 分页与 `16 MiB` 扫描硬顶、`WALWriter` 热路径零属性查找；15,955 Java 单测 + 95 前端单测 + 6/6 JaCoCo/SpotBugs，零热路径退化）
- **`Innovation B (v7.4.0)`**：✅ 已完成（PR #7 – PR #12，AI Agent / LLM 单进程统一冷热记忆层：MVP-1/MVP-2、HNSW/SQ8、硬预算冷段驱逐、`consolidate`、无状态 `/mcp`、真实 R1/R2 11/11 验收、真实 `v7.3.5 → v7.4.0` G0–G6 升级恢复门禁与 `release.yml` 闭环；`v7.4.1` E1–E5 契约冻结待后续迭代）
- **`Stage 4 (v7.5.0)`**：Batch 3 Multi-Raft / 2PC / RPC 加固
- **`Stage 5 (v7.6.0)`**：分布式混沌线性一致性与 1PC / Async Commit / LeaseRead / Pipeline
- **`Stage 6 (v8.0)`**：深度 Leveled Compaction + Blob/KV 分离 + S3 归档 + Route 1
- **`Stage 7 (v9.0)`**：动态拓扑生产接线
- **双云自动化门禁**：常规单测在本地 WSL2 运行；每个 Batch / Wave 完成本地 CI 准备合入 `develop` 前，若存在 `.env.cloud-test.local`，必须跑通 `./scripts/cloud-gate.sh --quick` 全绿才允许宣告完成（缺失该文件时安全跳过 `exit 0`，零影响开源用户与 GitHub CI）；发版 / 性能波次加跑 `./scripts/cloud-gate.sh --bench`。
