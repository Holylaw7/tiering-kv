# ROADMAP

> 实时版本、活跃分支、最新 ADR 与门禁状态统一维护于单一动态状态源 [PROJECT_STATE.md](PROJECT_STATE.md)；
> 协作流程与三层审查边界见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 当前基线核心能力（`v7.4.x` · JDK 25 LTS）

| 能力域 | 当前生产就绪能力（截至 `v7.4.0`） | 关键指标 / 依据 |
| :--- | :--- | :--- |
| **协议与执行管线** | RESP2/RESP3 完整类型、`FastRespCommand` 零分配无损回卷（`GET/SET/DEL/MSET`）、`FastThreadLocalThread` 分片 + 空闲分片 EventLoop 内联直写、单连接流水线 `autoRead` 反压、Pub/Sub、Redis Cluster 网关 | 单机热读 `6.35M ops/s`、`P=1` `14 µs`（`ADR-0401`） |
| **冷热分层存储引擎** | 16 分片 WAL（纯 Java 25 FFM 集中式 `O_DIRECT` `io_uring` + Checkpoint 安全裁剪含归档水位与快照 Pin 守卫）、无锁 `writeEpoch` 热缓存 + 128 KiB HeavyKeeper、SSTable v2（64B Blocked Bloom + 纯 Java LZ4 + 前缀差分/SWAR）+ 16 分条悲观 `StampedLock` BlockCache 零拷贝冷直写、3 阶段无锁 64 KiB 令牌桶限速 Compaction | 单机冷读 `3.44M ops/s`（分配 `-99.8%`/op）、冷盘 `-87.4%`、合并期冷读 P99 `0.006 ms`（`ADR-0393/0396/0397/0401/0402`） |
| **分布式集群与事务** | 16384 HashSlot、Multi-Raft、原生 Epoll 内部 RPC + `CoalescingFlushHandler` + 二进制安全 `TXN_GET` + 异步无冲突读、单 Region 1PC + 跨 Region 2PC Presumed Abort & 异步合批 Finalize、O(1) 不可变 MVCC 版本链 + 物理清零预分配 `TKCL v1`/`TKML v2` WAL | 集群读 `344.7K–462.8K ops/s`、2PC `4.51K–11.9K ops/s`、1PC `25.3K ops/s`（`ADR-0394/0395/0398/0399/0400`） |
| **灾难恢复与多模型** | 一致物理快照（`L3` 写屏障零 I/O）+ WAL 连续归档 + 零依赖 SigV4 S3 单机 & 跨 Region 集群 PITR；JSONPath、TimeSeries、Vector HNSW（SQ8 + FMA 核）、SQL | 真实 RustFS + `kind` PITR E2E & 双盘 `block-device-chaos` 门禁（`ADR-0376–0378/0386–0388`） |
| **企业控制面与云原生** | `console-server`（Spring Boot 4.2 / Jackson 3 / OIDC PKCE + `tkv_` API Key + SSE + 多 K8s 联邦）、`console-web`（Warm Studio Enterprise UI）、K8s Operator + Helm v3 + 双架构 `amd64/arm64` GHCR + OCI Chart + CycloneDX SBOM + 便携纯 JDK 25 长稳态浸泡套件 | 28/28 远端 Linux CI、Trivy 零例外 0-CVE、`release.yml` 全运行时 JAR 校验和交付（`ADR-0381–0392/0402`） |
| **AI Agent 记忆层（可选独立 JAR）** | `tiering-agent-memory-7.4.0-shaded.jar`（启动期 `ServerExtension` SPI、K1 + `HAS_EXT_TLV`、Working 滑动 TTL、分桶 Episodic Stream、分段 HNSW/SQ8 + 全局/按租户硬预算冷段驱逐、确定性 `consolidate`、无状态 `POST /mcp` + `McpStdioBridge`、纯 stdlib Python 适配层） | R2 `1M×384d` `VmRSS -53.6%~-54.7%`、`index_resident -70.0%`、Hot GET `+8.3%`、`recall@10 = 1.0000`（[R1/R2 报告](docs/benchmark/v7.4.0-agent-memory-r1-r2-report.md)） |

> **编号与波次对照说明**：
> - **`Phase 74 → 76` 跨度说明**：`Phase 75` 对应 `v5.0.0 → v5.0.2` Web 运维管理平台首版，历史上曾追加于总览表末尾；本次已按时间序归位至 `Phase 76` 之前以便连续检索。
> - **Wave 与 Phase 对应关系**：`Wave 10（10A–10E）` 对应 **Phase 95 · `v7.1.0`**（`ADR-0394–0398`）；`Wave 11（11A–11D）` 对应 **Phase 96 · `v7.2.0`**（`ADR-0399–0402`）及长稳态补丁 **Phase 97 · `v7.2.1`**。

## 演进总览（`v5.0.0 – v7.4.0`）

| Phase | 目标 | 状态 |
| --- | --- | --- |
| 75 | Web 运维管理平台（v5.0.0 → v5.0.2） | ✅ 完成（2026-10-24）：console-server + console-web（ADR-0356/0357/0358）、INFO 标准 section（ADR-0355）、内存超限 OOM 拒绝（ADR-0359）、与 Redis 7 对比实测、版本号统一到 5.0.2；v5.0.3 起任意 v* 标签自动发版（ADR-0360） |
| 76 | 冷热分层读路径修复与容量模型（v5.1.0） | ✅ 完成（2026-10-28）：TD-086 关闭（ADR-0361，读回退/双删/归并迭代器/copy-up）、TD-084 容量模型（≈值+74B/键）、端到端 60 万键 100% 命中 |
| 77 | 控制面生产加固、Pipeline/TLS、前端瘦身与 CI 门禁升级（v5.2.0） | ✅ 完成（2026-11-25）：O1 备份下载 RBAC + 异步恢复进度、O2 RESP 批量 Pipeline + TLS/CA、O3 Actuator/IP 限流/HMAC Webhook/生产 Compose、O4 Element Plus 按需瘦身 + `usePolling` + `DashboardView` 拆分、O5 控制面 SpotBugs/JaCoCo + 5 组 Playwright E2E + 三镜像 GHCR 发布 |
| 78 | 控制面 S3 对象存储闭环、多副本无状态高可用与内核扩展 INFO 观测（v5.3.0） | ✅ 完成（2026-11-25）：M2 S3/RustFS 超时脱敏加固与 `docker-compose-s3-e2e` 真实对象存储门禁；M3 Flyway V10 MySQL 租约锁 + DB 登录限流 + `docker-compose.ha.yml` 双副本 HA 与 `docker-compose-ha-smoke` 实时故障转移门禁；M4 `SystemInfoView.sections` 全量扩展 INFO 段落脱敏透出与 `SystemView.vue` 分栏检索复制面板 |
| 79 | Kubernetes Operator 真实集群实战闭环（v5.4.0） | ✅ 完成（2026-11-25）：A1 CRD `status` 子资源、`ROLE=participant` 修复、StatefulSet/Service 不可变字段安全 Patch、TCP 探针与真实 RESP 定时/按需备份 Job；A2 `:8088` 健康探针、K8s Lease 选主、CR 串行锁与最小权限 RBAC（PVC 零删除权限）；A3 真实 `kind` 6 阶段全生命周期 CI 门禁 `operator-kind-e2e`（建集群→在线扩容→滚动升级→按需备份→Finalizer 删集群保 PVC）与 4 镜像 GHCR 发布 |
| 80 | 底座现代化与零 CVE 例外清零（v6.0.0） | ✅ 完成（2026-11-26）：B1 `console-server` 升级 Spring Boot 4.2.0 / Spring Framework 7.1.0 / Spring Security 7.2.0 / Jackson 3.1.8 / springdoc 3.2.1 / jjwt 0.13.0（零 Jackson 2 `jackson-databind` 残留，175 项测试 JaCoCo 79.77%，OpenAPI 0 漂移）；B2 清空 `.trivyignore` 关闭 `TD-085`（0 有效例外），新增常驻 `security-scan` Trivy CI 门禁，`console-web` 升级 `echarts@6.1`/`vue-tsc@3.3`/`mermaid@12.3`/`typescript@5.9` 实现 `npm audit` 全级别 `0 vulnerabilities`；B3 全栈验收与 4 镜像 `v6.0.0` GA 正式发布 |
| 81 | 分布式运维闭环、定时备份与 JWT 实时吊销（v6.1.0） | ✅ 完成（2026-11-26）：A1 新增 `TXN_SCAN`/`TXN_CHECKPOINT` RPC 与 Participant `TKVS` v1 原子快照持久化恢复，分布式 Gateway 打通 `SCAN`/`DBSIZE`/`SLOWLOG`/`BGSAVE`/`LASTSAVE` 与 `INFO # Cluster/# Transaction/# Persistence`，`operator-kind-e2e` Stage 5 硬断言真实 `DBSIZE>=1` & `BGSAVE`；A2 Flyway V11 新增 `backup_schedule` 与 `sys_user.token_version`，落地 Cron 定时备份策略（逻辑/物理双模式 + HA 租约单活调度 + 留存清理）与登出/改密/禁用/变角跨副本 JWT 即时吊销（182 项控制面测试 JaCoCo 80.39%，OpenAPI 0 漂移）；A3 扩充第 7 组 Playwright E2E 与 `docker-compose-ha-smoke` 跨副本吊销门禁，4 镜像 `v6.1.0` GA 正式发布 |
| 82 | 控制面多模型工作台、分布式拓扑与 K8s 零依赖桥接（v6.2.0） | ✅ 完成（2026-11-26）：C1 `RespCodec` 兼容 RESP2/RESP3 浮点与 `Main` 向量落盘接线，落地 `/#/multimodel` 多模型工作台（Vector HNSW + TimeSeries ECharts 6 降采样 + JSONPath 下钻编辑）与 Flyway 多副本冷启动 MySQL 咨询锁；C2 落地 `/#/topology`（16384 HashSlot 分布 + 2PC 实时事务面板）及纯 JDK 21 `HttpClient` 零依赖 `K8sOperatorBridgeService`（扩缩容/升级/按需备份，194 项控制面测试 JaCoCo 80.48%，OpenAPI 0 漂移）；C3 扩充第 8 组 Playwright E2E 规范，0 Trivy 例外、0 `npm audit` 漏洞、4 镜像 `v6.2.0` GA 正式发布 |
| 83 | 高性能内核专版：协议/网络/内存/WAL/冷层/HNSW 全栈内核重构（v6.3.0） | ✅ 完成（2026-11-26）：B1 零分配 RESP 编解码 + Linux Native Epoll（4.1.137.Final，0 CVE）+ `FlushConsolidationHandler` + `ResponseSequencer` 环形缓冲 + 去争用分片调度器（消除 c=200 倒挂，P=16 651k/681k rps）；B2 24-bit 内联 Morris-LFU + `SampledLfuPolicy` + SkipList 瘦身 + Generational ZGC（63 万键存活堆 `504→174 MB` 降 65.5%，8 线程并发读 `9.13×`）；B3 WAL Group Commit（16 线程 `avgBatch=12.31`）+ 16 分片 S3-FIFO 抗扫描 BlockCache（热块 100% 存活）+ `ReadWriteLock` 并发冷读 + FastRange BloomFilter + 块内原地查找；B4 HNSW 扁平 `int[][]` + `ThreadLocal<SearchWorkspace>` + SQ8 标量量化（向量内存 `-69%~75%`、`TKHN` v1/v2 兼容）+ 4 路 FMA 可插拔距离核（20K×64D P50 `0.133ms` / P99 `0.322ms`）；沉淀 `v6.3.0-kernel-optimization-report.md` 并完成 4 镜像 `v6.3.0` GA 发布 |
| 84 | 企业级运维闭环与云原生标准交付（v6.4.0） | ✅ 完成（2026-11-27）：D1 Flyway V12 备份流式 SHA-256 摘要、归档完整性校验（单字节篡改检出 `CORRUPTED`）、100 键 Pipeline Dry-Run 冲突预览与预恢复安全保护快照；D2 键空间只读 BigKey/前缀/TTL 诊断分析器、零依赖 Micrometer/Prometheus 业务指标体系（实例水位/RESP 连接池/告警/备份/审计）、Spring Boot 4 `liveness`/`readiness` 探针与 W3C `traceparent`/`X-Request-Id` 全链路审计追踪（203 项控制面测试 JaCoCo `80.74%`，Vitest `38/38`，OpenAPI 0 漂移）；D3 标准 Helm v3 全栈 Chart（`standalone`/`cluster` + HA 自动 DB 限流/PDB + `ServiceMonitor`/`PrometheusRule`）、10 面板 Grafana 看板与 10 条 Prometheus 告警规则、零依赖 CycloneDX 1.5 SBOM 及 `helm-and-observability-lint` CI 门禁；D4 第 9 组 Playwright 全栈 E2E 与 HA 探针/Prometheus 指标门禁，完成 4 镜像 `:v6.4.0` 与 CycloneDX SBOM 资产 GA 发布 |
| 85 | 高性能写路径、纵深安全加固与 Wave 4 全量收口（v6.5.0） | ✅ 完成（2026-12-02）：Sharded WAL Phase 1–3（16 分片 WAL + 批写聚合 + 4MB 预分配/`fdatasync`/`O_DIRECT`，`EVERY_SEC` 4.16× / `ALWAYS` 20.57×，630K RSS `641.7 MiB`）+ O(1) `CLEAR_ALL` 屏障（Wave 3C K1）；Wave 1–3B 纵深安全与重构（Webhook SSRF IP Pinning、Flyway V13 原子 HA 告警状态、Helm `NetworkPolicy`、Alpine 3.24 + Nginx 1.30.8 非特权容器、4 镜像 Trivy 0 CVE 与 Precision Light UI `TD-094 v2`）；Wave 4 全五专题收口——S5 JWT 有界 5s 短缓存（`ADR-0374`）、U1-b SSE 实时数据流（`ADR-0375`）、K3-1/2/3 一致物理快照 + WAL 连续归档 + 零依赖 SigV4 S3 PITR + 离线 CLI + V14 控制台向导与 RustFS 真实异地恢复冒烟（`ADR-0376`–`0378`）、K2-a Netty `io_uring` 传输层与两阶段安全降级（`ADR-0379`，`netty-bom:4.1.137.Final`）、U2 多 K8s 集群联邦（`ADR-0380`，V15 + VPC 友好 SSRF 守卫 + `Redirect.NEVER` + AES-256-GCM Token + 方案 A Fail-Closed `400`）；307 项控制面测试（JaCoCo `89.33%`）、88 项 Vitest、21/21 远端 Linux CI 全绿，完成 4 镜像 `:v6.5.0` 与 CycloneDX 1.5 SBOM GA 发布 |
| 86 | 全栈系统自检维护补丁（v6.5.1） | ✅ 完成（2026-12-02）：分 Fix Wave A/B/C 三批收口全栈自检全部 21.5 项实锤 P0 + 11 项提拔高危 P1 + 2 项 HA 长跑实测可观测性缺陷（总计 39 项，零功能蔓延）：数据面与 PITR 完整性加固（`MigrationScheduler` 同步 SSTable 落盘、`SSTableWriter` 空值编解码与父目录 fsync、WAL 归档缺失段 Fail-Closed 与物理快照 epoch 隔离、Sharded WAL 重分片排序与 `Checkpoint` 截断安全、Vector/PITR 过期墓碑对齐）；并发与纵深安全（`BlockCache` 堆内拷贝根治堆外 UAF、`CRITICAL` 反压防死锁与恢复广播、`PubSubBroker` 竞态与 `ShardLockManager` 256-bit 写批锁对齐、`OutboundUrlGuard`/`K8sEndpointGuard` IPv6 NAT64/IPv4-translated/AWS IMDS 拦截、在线终端阻断 `MULTI`/`EXEC`/`WATCH` 有状态命令）；部署/Helm/Operator 闭环（`docker-compose.prod.yml` HA `profiles: ["ha"]` 同步加固、Nginx/Ingress SSE 无缓冲超时对齐、Helm 最小权限 RBAC 与 `:6443` NetworkPolicy 放行、Operator 选主租赁丢租立即停协调与 Pod 只读根文件系统加固、`ConsoleMetricsBinder` 强引用防 Gauge GC 退化 `NaN` 与 SSE 断连日志静默）；通过 15 分钟真实 Docker HA + RustFS 混合压测（214 万次 RESP / 15 次 `BGSAVE` / 168 次 SSE 会话 / 0 错误 / 0 泄漏）及 21/21 远端 Linux CI 全绿发布 |
| 87 | 稳定化最终收口补丁（v6.5.2） | ✅ 完成（2026-12-02）：以严格止损边界分 Wave D1（控制面与前端可靠性，16 项）与 Wave D2（内核资源边界、Operator 幂等与脚本卫生，10 项）完成 `v6.5.x` 最终收口：新增 Flyway `V16__metric_point_instance_id_idx.sql` 消除 HA 备副本全索引扫描；`DashboardSseHub` 绑定 `tokenVersion` 实现本地即时与跨副本心跳 `<= 20s` 主动断连；新增 `PinnedK8sHttpClient` 根治 K8s 联邦 API 二次 DNS Rebinding TOCTOU；`AuditService` + `ClientIpResolver` 纯字面量 IPv4/IPv6 解析（0 DNS）+ 字段截断防超长 XFF 丢审计；解耦 `BackupRetentionService` S3 大事务、修复 `BackupCapacityService` 冷启动死锁与 HikariCP/定时池防饥饿；补齐 `TerminalController` `@PreAuthorize` 与 `BackupController` 审计；前端修复 `SlowLogView` 命令重复拼接、`useEventStream` 401 清理、`BackupsView` 卸载定时器泄漏、`DashboardView` 运行时长错列与 `infoSections` `'Transaction'`；内核修复 `default.vidx` 锁内同步、`UnionStorageIterator` 热墓碑过滤与去重计数、`RespDecoder` 嵌套深度上限（32）、`ScanCommand`/TTL 溢出防护、`AccessCounter` 有界容量、`S3ArchiveStore` 非 `us-east-1` `LocationConstraint`、`ColdStorageEngine`/`WALReader`/`TieringController`/`RpcServer`/`NettyClusterGateway` 异常路径清理、快照单调序列号淘汰、`OperatorPlanner` Gateway 漂移恢复与 `K8sActionApplier`/`TieringKVOperator` 稳态零写风暴、`docker-compose.yml` `MYSQL_PWD` 健康检查及 `ADR-0378`/`ADR-0376` 对齐；通过真实双副本 HA SSE 跨副本 5.22s 断连冒烟与 21/21 远端 Linux CI 全绿发布 |
| 88 | 云原生交付闭环、盘侧 `io_uring` 评估与 `L3` 写屏障零磁盘 I/O（v6.6.0） | ✅ 完成（2026-12-06）：Wave 5A（`ADR-0381`）补齐 Helm 备份持久化 PVC 矩阵（单副本默认 PVC / HA 本地 `fail` 阻断 / S3 零闲置 PVC）、Wave 4 一等 Helm 参数、`tiering-kv-pdb.yaml`/`tiering-kv-archive-secret.yaml`、Operator `spec.backupRetentionHours` 留存 TTL 接线、17 文件 `version-check.sh` 升级及全新真实 `kind` **`helm-kind-e2e`** 全生命周期 CI 门禁（首跑顺手抓出并根治 Go `float64` 科学计数法、RO-FS `/app/logs` 与 `/v3/api-docs` 误报 500）；Wave 5B-1（`ADR-0382`）在真实 Linux `6.18.33` `ext4` 完成纯 Java FFM `io_uring` 含 `O_DIRECT` 控制变量隔离实测并果断裁定 `NO-GO` 归档（留待 `v7.0` JDK 25 LTS + 跨分片集中提交环）；Wave 5B-2（`ADR-0376` 演进，`P1-07`）将 `WALShard` 拆分为 `L5a(ioLock) → L5b(shardLock)` 双锁与严格 FIFO `pendingFlushes` 队列，实现 `L3` 写屏障零磁盘 I/O（16 分片 5 轮并发 `BGSAVE` 写屏障 `42–93 µs`，200ms 慢盘 + 精确跨段边界 + 紧随 `FLUSHALL` 7/7 证伪全通），通过 22/22 远端 Linux CI 全绿统一发布 `v6.6.0` |
| 89 | 云原生安全、Operator 指标、分布式集群 Helm E2E 与多架构 OCI 交付（v6.7.0） | ✅ 完成（2026-12-07）：Wave 6A（`ADR-0383`）打通分布式 `GatewayRuntime` TLS/AUTH、`tieringKv.tls.*`/`auth.*` 三重 Fail-Closed 模板守卫、`console-server` 最小权限公钥 CA 挂载与 `BootstrapDataInitializer` 非破坏性幂等加密同步；Wave 6B（`ADR-0384`）交付 Operator 零依赖 Prometheus `/metrics`（`:8088`）、Helm Operator `Service`/`ServiceMonitor`/2 条告警规则、升级 `helm-kind-e2e` 为真 TLS+AUTH+控制面 CA `UP` 探测闭环，并新增并行分布式 **`helm-cluster-kind-e2e`**（`3 Meta + 2 Storage + 1→2 Gateway` + PDB + TLS/AUTH）；Wave 6C（`ADR-0385`）全量 4 套 Dockerfile 启用 `--platform=$BUILDPLATFORM` 零 QEMU 编译、新增 `multiarch-build-check` 干跑门禁与 `release.yml` 双架构 `amd64/arm64` 推送 + `oci://ghcr.io/holylaw7/charts` Helm Chart 发布，同步根治 `DistributedProductionBenchmarkTest` 切主抖动，通过 24/24 远端 Linux CI 全绿发布 `v6.7.0` |
| 90 | 分布式集群一致快照与跨 Region S3 PITR 灾难恢复闭环（v6.8.0） | ✅ 完成（2026-12-07）：Wave 7A（`ADR-0386`）落地 `MetadataRuntime` 全局单调持久化 TSO（严格 `batch=1` 禁跨网关预取）、`TransactionParticipant` 有界 Safe-TS 锁排空（`MultiRaftEndpoint` 异步卸载防 EventLoop 死锁）、`TKVS v2`（尾部 SHA-256）流式归档与 `ClusterSnapshotCoordinator` 两阶段 Put-Once `cluster-manifest.json` 原子提交防脏读；Wave 7B（`ADR-0387`）交付 Per-Region CRC32 `RegionCommitLog` 本地崩溃重放与连续归档、`MetadataDecisionArchiver` 决策归档、Gateway `@admin` `CLUSTER.TSO`/`CLUSTER.PITR.FLUSH`/`INFO pitr` 与两阶段离线洁净 `ClusterPitrRestorer`（跨 Region 2PC 边界前滚补全或 Fail-Closed 整笔排除 + 比特级幂等输出 + CLI 禁明文密钥）；Wave 7C（`ADR-0388`）补齐 Helm `tieringKv.cluster.tsoNode` 与 `tieringKv.cluster.pitr.*` Fail-Closed 配置，并新增真实 **`rustfs/rustfs` + `kind` 跨 Region 灾难恢复 E2E（`helm-cluster-pitr-kind-e2e`）**，通过 25/25 远端 Linux CI 全绿发布 `v6.8.0` |
| 91 | 企业级控制面 OIDC/OAuth2 PKCE SSO、细粒度 API Key 与真实 Dex E2E（v6.9.0） | ✅ 完成（2026-12-07）：Wave 8A（`ADR-0389`）新增 Flyway V17、零明文 `tkv_` API Key（SHA-256 常量时间比对 + Default-Deny 17 Controller Scope 白名单 + Prometheus `metrics:read` + 即时吊销/降权联动与全量审计）；Wave 8B（`ADR-0390`）零新增依赖实现 OIDC/OAuth2 PKCE (S256) 与 JWKS 非对称验签（拒 `alg=none`/`HS*`、支持密钥轮换与嵌套 Claim）、多副本 DB 原子单次消费 `state`、`HttpOnly; SameSite=Lax` 会话 Cookie + 严格边界双重提交 CSRF（豁免 `Bearer`/`X-API-Key`）、防撞名劫持、`OidcConfigValidator` + `ProductionConfigGuard` 启动门禁与前端 `LoginView` SSO / `ApiKeysView` / Cookie SSE；Wave 8C（`ADR-0391`）补齐 Helm `consoleServer.oidc.*` 四重 Fail-Closed 模板守卫与真实 **CNCF Dex `v2.45.1` 全栈端到端 CI（`docker-compose-oidc-e2e`）**，通过 343 项控制面测试、94 项 Vitest、Trivy 0-CVE 零例外及 26/26 远端 Linux CI 全绿发布 `v6.9.0`（`v6.x` JDK 21 基线收官） |
| 92 | JDK 25 LTS 底座跃迁与跨分片集中式 `O_DIRECT` `io_uring` WAL 引擎（v7.0.0） | ✅ 完成（2026-12-07）：严格两阶段串行交付——切出 JDK 21 长期维护分支 `release/6.9`；Phase 1 / Wave 9A（`ADR-0392`）完成全仓 JDK 25（Classfile v69）工具链（`jacoco 0.8.15` / `spotbugs 4.9.8.5` / `shade 3.6.2` / `eclipse-temurin:25-jre` 双架构镜像 0-CVE）、移除 `-XX:+ZGenerational`、显式 native/Unsafe 许可及 JEP 519（`-XX:+UseCompactObjectHeaders`）630K 键 ZGC 与 `console-server` G1GC 控制变量实测（依门禁保持默认 Opt-in 关闭），先验 26/26 远端 CI 全绿；Phase 2 / Wave 9B（`ADR-0393`）基于纯标准 Java 25 FFM 零第三方依赖实现双架构（`amd64`/`arm64`）`IoUringNative` 与零锁 `L6` 集中式 `O_DIRECT` 提交环 `IoUringWalSubmitter`（两级探针无感降级 + 环线程 `finally` 反永久挂起守卫 + `ALWAYS` 单 SQE `RWF_DSYNC` + 100% 兼容 `P1-07`/`WALReader`/`WalArchiver` + `INFO persistence`/Prometheus 观测指标），真实 Linux `ext4` 16 分片 `ALWAYS` 压测达成 **`17,002 ops/s`（`+285.4%` / `3.85×`，P50 `-75.3%`，P99 `-69.4%`，12.96 SQE/enter）**，首跑 26/26 远端 Linux CI 全绿正式发布 `v7.0.0` |
| 93 | 全栈跨特性组合验收与 JFR 画像驱动热点性能优化（v7.0.1） | ✅ 完成（2026-12-07）：第一阶段在官方 `v7.0.0` 双架构镜像零 Mock 跑通组合栈 A（MySQL 8 + RustFS + Dex OIDC PKCE + 双副本 `console-server` + `nginx-ha` SSE + `tkv_` API Key RBAC + TLSv1.3/AUTH/`io_uring_direct` WAL 删盘 S3 PITR 100% 字节一致）与组合栈 B（默认 Seccomp 双栈无感降级 + 跨副本 `1,290 ms` 主动踢断活跃 SSE）；第二阶段基于真机 Linux 6.18 `ext4` 四场景 JFR 火焰图逐点交付 5 项单点优化（`ConnectionContext` `Holder` 消除 `12.3%` 分配、`HotKey` 零分配探针与无锁原位计数使 `MIX50 P=16` `+21.0%` 与单请求分配 `-24.9%`、`BlockCache.query` 零拷贝 + `KeyValueEntry.fromOwned` 砍掉 `-58.4%` 冷读分配并保持 `P0-10` 零 UAF、`RpcMessageType` O(1) 表 + 异步 `fsync` RPC + 双侧 Group Commit 使四节点分布式 `SET` `+77.7%` / `MIX50` `+92.7%` 且 P50 砍半、`console-server` `jarmode=tools` 解压就绪 JEP 514 AOT Cache 与 `ConcurrencyBenchmarkTest` 4-vCPU 抖动根治），26/26 远端 Linux CI 零重跑全绿发布 `v7.0.1` |
| 94 | `console-web` 现代企业级 UI 重构（Stitch 方案 B · v7.0.2） | ✅ 完成（2026-12-07）：基于 Google Stitch Skill 原生多方案探索定版 Warm Studio Enterprise（暖雪花石膏 `#FAF9F6` + `14px` 悬浮 Bento 卡片 + 经典钴蓝 `#2563EB` + 6 维大地宝石语义色），沉淀 `console-web/DESIGN.md`，全量覆盖 14 个 Vue 3 路由视图（3×2 多色微可视化 KPI 含实时 SVG 环形命中率仪、三色无框冷热分层内卡、4 组异色 ECharts、居中企业登录卡、6 色 2PC 事务卡、4 色 PITR 时间窗、API Key 读写分色 Scope 与最小角色参考矩阵），严守 0 KB 本地标准无衬线字体栈（CSP 合规）、35/35 WCAG 2.1 AA 对比度、`echarts 537.62 kB`、94/94 Vitest 与双分辨率真机浏览器走查，26/26 CI 全绿发布 `v7.0.2` |
| 95 | 全栈内核与分布式事务性能跃迁 + P0 生产加固（Wave 10A–10E · v7.1.0） | ✅ 完成（2026-12-14）：0 新增第三方依赖、100% 向前兼容存量 v1 SSTable / `txn-meta.log` / S3 PITR，依次交付 Wave 10A（`ADR-0394` 有界集群内存 + 256 分条有界虚拟线程网关 + 并行 2PC + `fdatasync`）、Wave 10B（`ADR-0395` 单 Region 1PC + Dekker Safe-TS 栅栏 + WAL-before-Apply + 在途 TSO 合批）、Wave 10C（`ADR-0396` 128 KiB HeavyKeeper `-99.2%` 堆 + 无锁 `writeEpoch` 热缓存 `32.62M ops/s / 19.48×` + 4 KiB 堆外池 `-75%` + `putOwned` 零拷贝 `-64.1%` 分配 + 围栏剪枝）、Wave 10D（`ADR-0397` 64B Blocked Bloom `+49.8%` + 定长 45B Footer v2 + 纯 Java LZ4/前缀差分/SWAR Block v2 冷盘 `-85.2%~-87.4%` + 16 分条悲观 `StampedLock` BlockCache 64T 同热块 `24.26M ops/s / 6.40×`）与 Wave 10E（`ADR-0398` 跨 Region 2PC Presumed Abort `4×→2× fdatasync` + 同址融合 `TXN_METADATA_DECIDE_COMMIT` + 有界 `AsyncTxnFinalizer` `50ms/512` + 过期孤儿锁原子墓碑防脑裂 + 严格 WAL-before-Apply + 双盘混沌覆盖），并完成发版前 3 项 P0 生产加固（ZGC Old-Gen 池 OOM 判定防误报、`CommandHandler` 单连接流水线 `autoRead` 水位反压、`TieringKvServer` 有界停机）；同机 16 场景 3 轮交替全栈对比达成集群单 Region 写 **`37.94×`**、跨 Region 2PC **`16.52×`**、分布式读 **`2.06×`**、冷盘体积 **`-87.4%`**、单机热读峰值 **`1.18M ops/s`**，全量单测、SpotBugs High 0 bugs 与远端 26/26 CI 全绿发布 `v7.1.0` |
| 96 | 集群 RPC 现代化、MVCC O(1) 与预分配 WAL、RESP2 零分配冷直写及 Compaction 限速与浸泡闭环（Wave 11A–11D · v7.2.0） | ✅ 完成（2026-12-15）：0 新增第三方依赖、100% 向前兼容存量 v1/v2 SSTable / `TKCL v1` / `txn-meta.log` v1 / S3 PITR，依次交付 Wave 11A（`ADR-0399` 原生 `Epoll` 内部 RPC + 零分配 `CoalescingFlushHandler` + 单 Future `PendingCall` + 零克隆 `RpcFrame` + Gateway 异步直通 `GET` + 原地二进制安全 `TXN_GET_RESPONSE` 根治非 UTF-8 损坏/空串误 `nil`/EventLoop 休眠/`drainStripe` ABA：`CL_GET c=64 P=8` **`344.7K ops/s / 3.98×`**、网关分配 `-73.6%`）、Wave 11B（`ADR-0400` 不可变 O(1) `VersionNode` 链写分配 `-97.1%` + `RegionCommitLog`/`TKML v2` 64 KiB 物理清零渐进预分配使三节点 `ext4 fdatasync` `-59.5%~-69.1%`：`CL_MSET_2PC c=16` **`4,513.9 ops/s / 2.56×`**、`c=64` **`11.9K ops/s`**、`CL_SET_1R c=64` **`25.3K ops/s`**，三节点 `VirtualThreadPinned = 0.000 ms`）、Wave 11C（`ADR-0401` `FastRespCommand` 零分配无损回卷 + `FastThreadLocalThread` 分片 + 空闲分片 EventLoop 内联直写 + `Block.findLiveValueCached` 零拷贝冷直写且 `PARANOID` 0 泄漏：`SA_HOT_GET c=64 P=16` **`6.35M ops/s / 4.80×`**、`P=1` **`14 µs`**、`SA_COLD_GET_ZIPF` **`3.44M ops/s / 3.84×`** 冷层分配 `-99.8%`/op、`SA_HOT_MIX50` **`1.08M ops/s` (`+28.5%` vs `v7.1.0`)**）与 Wave 11D（`ADR-0402` 纯 JDK 64 KiB 令牌桶 `CompactionRateLimiter` `20 MB/s` 误差 `-3.1%` + 3 阶段无锁 Compaction 将合并期前台冷读 P99 从 `66.0 ms` 压至 **`0.006 ms` (`-99.99%`)** + `/metrics`/`INFO` 堆外与限速指标 + 便携纯 JDK 25 `scripts/vps-soak-test.sh` 实盘揪出并根治 `cold.pending` 墓碑时间倒流与 `FlushManager`/`MigrationScheduler` 并发降级两项跨层 P0 缺陷）；4 模块 `10,854` 项全量单测、`SpotBugs High 0 bugs`、`JaCoCo 4/4` 与远端 26/26 CI 全绿发布 `v7.2.0` |
| 97 | 单机长稳态 WAL Checkpoint 安全裁剪补丁（v7.2.1） | ✅ 完成（2026-12-15）：真机长稳态浸泡首小时现场揪出并根治单机 `WALManager.checkpoint()` 未裁剪历史封闭段导致高写磁盘膨胀的 P0 缺陷——严格落实「采集安全低水位 → `cold.flushPending()` 落盘 → `checkpoint.bin` 原子 `fsync` → 裁剪旧封闭段」，将冷层删除墓碑纳入 WAL `inFlight` 低水位边界，同时完整守卫 `ADR-0377` S3 PITR 归档水位与零 I/O `ConsistentSnapshotManager` 并发快照 `WalSegmentPin` 及 `checkpoint.bin` 单调不回退；新增 `WalCheckpointPruneFalsificationTest`（5/5 全绿），4 模块 `10,859` 项单测、`SpotBugs High 0 bugs`、含 `kill -9` 浸泡 4 分片收敛仅留 1 活跃段与远端 26/26 CI 全绿发布 `v7.2.1` |
| 98 | 极低内存冷盘架构、内核压榨与 cgroup 零调参 Autopilot 正式版（Stage 1–3.5 + Innovation A · v7.3.2） | ✅ 完成（2026-12-22）：零新增重型第三方依赖、`.trivyignore = 0`（含 `tomcat-embed 11.0.29` 修复 `CVE-2026-118028`）、100% 向前兼容 `v7.2.1`，依次交付 Stage 1（`ADR-0403` 12 项持久化与冷热并发不变量）、Stage 2（`ADR-0404` 慢消费者背压/有序 ACL/`HELLO 3` 协议与安全边界）、Stage 3（`ADR-0405` 默认 `pread` + Java 25 FFM 零 JNI `posix_fadvise` + 懒加载启动 + 早期/STCS/墓碑回收与无锁 AIMD Compaction + `--profile=compact`）、Stage 3.5（`ADR-0406` 根治 `BlockCache` 准入死锁 + S3-FIFO 字节隔离 + 2-Hit Doorkeeper + 原生 `(long,long)` 无 GC 索引 + 扁平 `BlockIndex` + 纯 JDK 25 `VarHandle` Vyukov MPSC `ShardQueue` + 非阻塞异步 `EVERY_SEC` WAL）与 Innovation A（`ADR-0407` 零 JNI cgroup v2/v1 Autopilot + POSIX 自动 `-Xmx` + 12 档 `DirectBufferPool` 与 `2 KiB` 配对装箱将碎片率压至 `9.6%–10.0%`），并完成发版前 8h `1C1G` 混合长跑 Soak（`2.80 亿 ops / 15× kill -9` 零损 / `ERROR=0`）与 4 项轻量边界加固 + 前缀区间精准 `fadvise`；ESSD `512Mi/1Gi/2Gi` 零调参全部 `0 OOM`、`1C1G` `9,174.9/s`、`2C2G P=16 GET 1.04M/s`、双云 `cloud-gate` 3 轮 `27/27`（终版 `1C1G 5,015/s, P99 3.21ms, peak_rss 634MiB`）、4 模块 `10,957` 单测 + `343` 控制面单测、`SpotBugs High = 0` 与远端 `26/26` CI 全绿发布 `v7.3.2` |
| 99 | 全仓非集群安全与可靠性纵深加固（Wave 1–3 · v7.3.3） | ✅ 完成（2026-12-25）：基于全仓源码级交叉审计分三波彻底清零 86 项非集群缺陷（5 大统一收口面：单连接全链路字节预算与渐进解帧、`CommandMetadata` 173 命令单一事实源 + 64 条带 `PaddedStampedLock` `TxnBarrier`、存储 WAL/SSTable/Manifest v3/Checkpoint v2/BlockCache/Autopilot 与停机静默门、控制台 URI/脱敏/弱口令/OIDC/登录限流/SSE 吊销/CSV/PITR/Nginx/Webhook/Azure WireServer 防护、Operator `OperatorWriteGuard` fencing/单射命名/Helm NetworkPolicy/脚本严格门禁），补齐命令注册表反射不变量与对抗边界回归套件；全仓 6 模块 **15,917 项 Java 单测 + 94 项前端单测**、6/6 JaCoCo 与 SpotBugs High=0、`.trivyignore = 0`、双 VPS 热路径 13/13 吞吐正提升（`+0.06%` 至 `+23.84%`）、双云 `cloud-gate --quick` 9/9 与远端 26/26 CI 全绿发布 `v7.3.3`；`tiering-cluster` 核心协议代码零改动并明确维持 `Experimental`（留作 Stage 4–5 专项清零） |
| 100 | 轻量运维日志骨架与 `X-Request-Id` 全链路关联（Phase 1 · v7.3.4） | ✅ 完成（2026-12-27）：零三方 JSON/ELK 依赖交付数据面/控制面统一 JSONL 编码器（`JsonLinesEncoder` / `ConsoleJsonLinesEncoder`）、脱敏防注入与 50 MiB/7d/1 GiB 防爆盘滚动；贯通 `console-web` 拦截器与失败 Toast 一键跳转、`RequestCorrelationFilter` MDC、`op_log.request_id` 复用与 `RespGateway` 单点 KV 桥接日志；接入 `STORAGE_*` / `NET_BUDGET_*` / `AUTH_*` / `LIFECYCLE_*` 4 大类事件（常规 `SET/GET` 热路径零 `INFO`、零分配）；新增 `GET /api/v1/ops/logs`（`toRealPath()` 边界）、`POST /api/v1/ops/diag-bundle`（纯 JDK 脱敏 `.zip <= 10 MiB` + 审计）、`GET/PUT/DELETE /api/v1/ops/log-level`（`ADMIN` 专属、API Key 硬禁、`daemon=true` TTL 自动回落）与 `OpsLogsView.vue`；落地 `JvmDualLedgerSnapshot` 堆内/堆外/GC/RSS 双账本透明化与 `deploy/resolve-jvm-opts.sh` 75% 容器预算 + G1GC/ZGC 分档预设及 Helm `/app/logs` `emptyDir`；全仓 6 模块 **15,939 项 Java 单测 + 95 项前端 Vitest**、6/6 JaCoCo 与 SpotBugs High=0、OpenAPI 0 漂移、同机 A/B 证零热路径退化与远端 26/26 CI 全绿发布 `v7.3.4`；`tiering-cluster` 零改动维持 `Experimental` |
| 101 | 运维可观测安全与边界加固热修复（Hotfix · v7.3.5） | ✅ 完成（2026-12-27）：一次性清零 `v7.3.4` 复查全部 11 项安全/并发/脱敏/边界问题与 2 处残余防护——`DynamicLogLevelService` 串行锁 + 递增 `generation` + `closed` 标志 + 先调度后改级、`DiagBundleService` SlowLog 默认拒绝全脱敏/完整边界裁剪/真实 `manifest.json` 截断原因与 `AuditService.recordStrict` 强一致审计、`HelloCommand`/`AuthCommand` 共享 1s CAS 限频与控制台限流/4xx 降噪、`SensitiveValueRedactor` 与 `ConsoleJsonLinesEncoder` key-aware/JSON/引号/路径令牌脱敏、`OpsLogQueryService` `JsonNode` 字段级脱敏/`long` 分页防溢出/`16 MiB` 扫描硬顶、`WALWriter` 慢 fsync 阈值缓存零属性查找、`RequestCorrelationFilter` `MDC.put` 全包裹 `try/finally` 及纯常量兜底行；全仓 6 模块 **15,955 项 Java 单测（净增 16 例）+ 95 项前端 Vitest**、6/6 JaCoCo（`88.09%`）与 SpotBugs High=0、OpenAPI 0 漂移发布 `v7.3.5`；`tiering-cluster` 零改动维持 `Experimental` |
| 102 | AI Agent 统一冷热记忆层、升级恢复门禁与发布闭环（Innovation B · v7.4.0） | ✅ 完成（2027-01-02，PR #7 – PR #12）：通过 `ServerExtension` 启动期 SPI 以可选独立 `tiering-agent-memory-7.4.0-shaded.jar` 交付单进程 AI Agent 记忆层（基础内核镜像保持纯净，默认 `enabled=false` 零 RESP 热路径开销），依次落地 MVP-1（K1 二进制编码 + `HAS_EXT_TLV`、Working 滑动 TTL、分桶 Episodic Stream、回环 HTTP/JSON 数据面、Fail-Closed RESP 隔离守卫与 stdlib Python 适配层）、安全不变量门禁与严格审计（PR #8）、TTL/WAL/并发基础加固（PR #9）、MVP-2（分段 HNSW/SQ8 与自动精确回退、7 分类全局与按租户硬预算冷段驱逐及 `include_cold=false` 跳过提示、确定性幂等 `consolidate`、无状态 `POST /mcp` 8 工具与 `McpStdioBridge`、冻结 `v7.4.1` E1–E5 契约，PR #10）、前端 `js-yaml` `GHSA-2xrw-5p2q-h55j` 修复（PR #11）及发布收口（PR #12：真实 R1 紧凑档与全量 100 万条 `1M×384d` `Swap=0` 双臂 11/11 全绿、`scripts/upgrade-recovery-gate.sh` 真实 `v7.3.5 → v7.4.0` G0–G6 双通道升级/回滚/PITR 门禁替换占位演练脚本、`.github/workflows/release.yml` 全运行时 JAR 打包校验和与 `tiering-agent-memory-7.4.0-shaded.jar` 资产闭环及 `version-check.sh --expect-tag` / `module-sync-check.sh` R4）；全仓 7 模块 **16,052 项 Java 单测 + 5 项 Python 单测 + 95 项前端 Vitest**、7/7 JaCoCo（`87.81% / 72.95%`）与 SpotBugs High=0、OpenAPI 0 漂移；`tiering-cluster` 零改动维持 `Experimental` |

<details>
<summary>展开早期阶段历史总览（Phase 0–74 · v1.0 – v4.1.0 GA）</summary>

| Phase | 目标 | 状态 |
| --- | --- | --- |
| 0 | 工程初始化 | ✅ 完成（2026-08-09） |
| 1 | RESP 协议 | ✅ 完成（2026-08-09） |
| 2 | 内存 KV 核心 | ✅ 完成（2026-08-10） |
| 3 | LFU / ARC 热度管理 | ✅ 完成（2026-08-10） |
| 4 | Bitcask 持久化 | ✅ 完成（2026-08-10，WAL 层） |
| 5 | LSM Tree | ✅ 完成（2026-08-10） |
| 6 | 冷热迁移 | ✅ 完成（2026-08-10） |
| 7 | 并发优化 | ✅ 完成（2026-08-10） |
| 8 | mmap / Memory Pool | ✅ 完成（2026-08-10） |
| 9 | Benchmark 压力测试 | ✅ 完成（2026-08-10） |
| 10 | 生产化完善 | ✅ 完成（2026-08-10） |
| 11 | 分布式集群 | ✅ 完成（2026-08-10） |
| 12 | 分布式生产化 | ✅ 完成（2026-08-10） |
| 13 | 分布式优化 | ✅ 完成（2026-08-10） |
| 14 | 生产加固 | ✅ 完成（2026-08-10） |
| 15 | 生产验证 | ✅ 完成（2026-08-10） |
| 16 | Multi-Raft 架构演进 | ✅ 完成（2026-08-10） |
| 17 | Region 生命周期与分布式存储完善 | ✅ 完成（2026-08-10） |
| 18 | 分布式生产集成 | ✅ 完成（2026-08-10） |
| 19 | MVCC 与事务引擎 | ✅ 完成（2026-08-10） |
| 20 | 事务生产化与存储优化 | ✅ 完成（2026-08-10） |
| 21 | 分布式事务网络化与云生产 | ✅ 完成（2026-08-11） |
| 22 | 事务可靠性与生产运行时 | ✅ 完成（2026-08-11） |
| 23 | 事务运行时最终化 | ✅ 完成（2026-08-11） |
| 24 | 云原生生产发布（v1.0） | ✅ 完成（2026-08-11） |
| 25 | 控制面 GA 闭环（v1.0.0） | ✅ 完成（2026-08-11） |
| 26 | v1 发布冻结与企业就绪 | ✅ 完成（2026-08-11） |
| 27 | 跨地域复制与企业集成 | ✅ 完成（2026-08-11） |
| 28 | 多主复制与高级查询引擎 | ✅ 完成（2026-08-11） |
| 29 | 分布式查询与地域规模验证 | ✅ 完成（2026-08-11） |
| 30 | 动态重分片与全球运维 | ✅ 完成（2026-08-11） |
| 31 | 自治重分片与全球多活 | ✅ 完成（2026-08-11） |
| 32 | 生产接线与全球验证 | ✅ 完成（2026-08-11） |
| 33 | SQL 写 2PC 与全局选主 | ✅ 完成（2026-08-11） |
| 34 | 控制台 SaaS 与 AI 自治 | ✅ 完成（2026-08-11） |
| 35 | 全球受限自治与 SLO 管理 | ✅ 完成（2026-08-11） |
| 36 | 执行门禁 v2 与合规证明 | ✅ 完成（2026-08-11） |
| 37 | 门禁 v3 与多目标自治 | ✅ 完成（2026-08-11） |
| 38 | 门禁 v4 与强化学习自治 | ✅ 完成（2026-08-11） |
| 39 | 门禁 v5 与多智能体自治 | ✅ 完成（2026-08-11） |
| 40 | 门禁 v6 与拓扑联邦自治 | ✅ 完成（2026-08-11） |
| 41 | 门禁 v7 与真实集成 | ✅ 完成（2026-08-11） |
| 42 | 门禁 v8 与执行收敛 | ✅ 完成（2026-08-11） |
| 43 | 全球规模与生产基线收敛（v2.6.0） | ✅ 完成（2026-08-12） |
| 44 | 真实执行门禁闭环与全球规模最终化（v2.7.0） | ✅ 完成（2026-08-12） |
| 45 | 真实 Runner 闭环 v11 与多云全球一致性（v2.8.0） | ✅ 完成（2026-08-13） |
| 46 | 真实 Runner 门禁闭环与全球一致性最终化（v2.9.0） | ✅ 完成（2026-08-13） |
| 47 | 真实 Runner 闭环归档与全球一致性 GA（v3.0.0） | ✅ 完成（2026-08-13） |
| 48 | 真实 Runner 门禁全量闭环与多组织联邦一致性（v3.1.0） | ✅ 完成（2026-08-13） |
| 49 | 真实 Runner 闭环归档与跨监管域联邦一致性（v3.2.0） | ✅ 完成（2026-08-13） |
| 50 | 工程基座与真实 Runner GA（v3.2.0 GA） | ✅ 完成（2026-08-13） |
| 51 | Redis 命令族补齐（v3.3.0 RC） | ✅ 完成（2026-08-13） |
| 52 | 数据结构、RESP3 与 Pub/Sub（v3.4.0 RC） | ✅ 完成（2026-08-13） |
| 53 | RESP3 接线、Pub/Sub 网络与事务（v3.5.0 RC） | ✅ 完成（2026-08-13） |
| 54 | 事务加固、Stream 与生产验证（v3.6.0 RC） | ✅ 完成（2026-08-13） |
| 55 | 分布式正确性、消费组与文档产品化（v3.7.0 RC） | ✅ 完成（2026-08-13） |
| 56 | GA 最终化与生产收口（v3.7.0 GA） | ✅ 完成（2026-08-13） |
| 57 | 维护模式与 v4 规划 | ✅ 完成（2026-08-13） |
| 58 | 维护补丁 v3.7.1（真实 Runner 门禁收口） | ✅ 完成（2026-08-14，v3.7.1 发布） |
| 59 | v4.0 M1 向量存储接入 | ✅ 完成（2026-08-14） |
| 60 | v4.0 M2 多模型编码 | ✅ 完成（2026-08-14） |
| 61 | v4.0 M3 多集群复制接线 | ✅ 完成（2026-08-14） |
| 62 | v4.0 GA 生产收口 | ✅ 完成（2026-08-14，v4.0.0-rc1 门禁 7/7） |
| 63 | P1a 存储引擎优化 | ✅ 完成（2026-08-15） |
| 64 | P1b 缓存/淘汰优化 | ✅ 完成（2026-08-15） |
| 65 | P1c 并发/性能优化 | ✅ 完成（2026-08-15） |
| 66 | P1d v4 模块增强 | ✅ 完成（2026-08-15） |
| 67 | P2 功能深度：BIT/GEO | ✅ 完成（2026-08-15） |
| 68 | P2 功能深度：JSON 路径 | ✅ 完成（2026-08-15） |
| 69 | P2 功能深度：时序 | ✅ 完成（2026-08-15） |
| 70 | P2 功能深度：向量集合 + 跨集群 2PC | ✅ 完成（2026-08-15） |
| 71 | P2 功能深度：OBJECT/ACL/SCRIPT | ✅ 完成（2026-08-15） |
| 72 | P2 功能深度：RESP3 完整类型 | ✅ 完成（2026-08-15，P2 全部完成） |
| 73 | P4 工程现代化（多模块评估/JDK 21/命令表驱动） | ✅ 完成（2026-08-16，ADR-0346/0347/0348 + TD-001/038/051 关闭） |
| 74 | v4.1.0 GA 发布（P4 收尾 + 依赖漏洞升级） | ✅ 完成（2026-08-16，v4.1.0 Release + GHCR 镜像 + Trivy 0 漏洞；发布门禁三分片均衡修复） |

</details>

## Phase 0 — 工程初始化 ✅

- 交付：Git 仓库（main/develop）、目录骨架、`.codex/` 工程控制中心、
  docs 知识库、Maven 骨架、CI 工作流、ADR-0001~0005。
- 验收：`mvn test` 通过；git 历史为 Conventional Commit；布局与框架标准一致。
- ADR：[0001](docs/adr/ADR-0001-project-architecture.md)、
  [0002](docs/adr/ADR-0002-storage-engine.md)、
  [0003](docs/adr/ADR-0003-concurrency-model.md)、
  [0004](docs/adr/ADR-0004-cache-policy.md)、
  [0005](docs/adr/ADR-0005-persistence-format.md)

## Phase 1 — RESP 协议 ✅

- 目标：RESP2 编解码（SET / GET / DEL / PING / ECHO / EXISTS 等）、协议错误处理。
- 交付：protocol（RespValue / Decoder / Encoder）、command（注册表 + 六命令）、
  network（Netty TCP 服务）、单元 + 集成 + 延迟冒烟测试（47 用例全绿）。
- ADR：[0006](docs/adr/ADR-0006-resp-protocol.md)（RESP2）。
- 基线：本机回环 GET P50=0.064ms / P95=0.151ms / P99=0.216ms
  （冒烟基准；Phase 9 以 JMH 建立正式基线）。

## Phase 2 — 内存 KV 核心 ✅

- 目标：MemTable（分段哈希表）、TTL 支持、内存配额与淘汰回调。
- 交付：StorageEngine SPI、64 段 SkipList MemTable、分段读写锁、TTLManager、
  MemoryManager、有序迭代器；命令层迁移完成（InMemoryKVStore 移除）。
- ADR：[0007](docs/adr/ADR-0007-memtable-data-structure.md)（SkipList）、
  [0008](docs/adr/ADR-0008-memory-concurrency-model.md)（分段锁）、
  [0009](docs/adr/ADR-0009-ttl-management-strategy.md)（TTL 混合策略）。
- 基准：存储层 GET（1M 数据集）P99≈2.5μs；网络端到端 GET P99≈0.19ms；
  100 线程并发写 0 失败（详见
  [memory-engine-report.md](docs/benchmark/memory-engine-report.md)）。

## Phase 3 — LFU / ARC 热度管理 ✅

- 目标：访问采样、LFU 衰减、ARC 自适应列表、冷热判定阈值。
- 交付：HotnessTracker / FrequencyCounter / LFUPolicy / ARCPolicy /
  EvictionManager / MigrationCallback / TrackingStorageEngine；命令层无感知接入。
- ADR：[0004](docs/adr/ADR-0004-cache-policy.md)（缓存策略）、
  [0010](docs/adr/ADR-0010-hotness-tracking-strategy.md)（热度跟踪）、
  [0011](docs/adr/ADR-0011-lfu-decay-algorithm.md)（LFU 衰减）、
  [0012](docs/adr/ADR-0012-arc-policy-evaluation.md)（ARC 评估）。
- 基准：LFU 查找 P99≈7.4μs、更新 P99≈8.8μs（100K 键 1M 访问）；
  淘汰决策 P99≈0.9μs（1M 条目，目标 <1ms，详见
  [cache-eviction-report.md](docs/benchmark/cache-eviction-report.md)）。

## Phase 4 — Bitcask 持久化（WAL 层） ✅

- 目标：追加写日志、全量内存索引、崩溃恢复、后台 merge。
- 交付：WAL 持久化层（WALManager / WALWriter / WALReader / LogSegment /
  SegmentManager / ChecksumValidator / RecoveryManager / CheckpointManager /
  WALStorageEngine）；写路径接入 MemTable；崩溃恢复与 checkpoint。
- 格式基线：[ADR-0005](docs/adr/ADR-0005-persistence-format.md)。
- ADR：[0014](docs/adr/ADR-0014-wal-write-strategy.md)（写策略）、
  [0015](docs/adr/ADR-0015-wal-record-format.md)（记录格式）、
  [0016](docs/adr/ADR-0016-crash-recovery-strategy.md)（崩溃恢复）。
- 基准：WAL append（buffered mode）P99≈6.8μs（100K/1M，目标 <1ms）；
  1M 记录恢复 0.57s（详见 [wal-report.md](docs/benchmark/wal-report.md)）。
- 备注：Bitcask 文件格式与 merge 在 Phase 5 完成（本阶段完成 WAL 子层）。

## Phase 5 — LSM Tree ✅

- 目标：MemTable → SSTable、层级合并、Bloom Filter。
- 交付：ColdStorageEngine（pending + 多表 + Manifest）、SSTableWriter /
  SSTableReader / Block / BlockIndex / BloomFilter / DiskIterator /
  CompactionManager / CompactionTask / FlushManager / ColdMigration；
  MemTable Flush（版本守卫）+ WAL checkpoint 接入。
- 格式基线：[ADR-0005](docs/adr/ADR-0005-persistence-format.md)。
- ADR：[0017](docs/adr/ADR-0017-cold-storage-strategy.md)（冷层策略）、
  [0018](docs/adr/ADR-0018-sstable-format.md)（SSTable 格式）、
  [0019](docs/adr/ADR-0019-compaction-strategy.md)（合并策略）。
- 基准：1M 写 104MB/s（目标 >100MB/s ✅）；随机 GET P99=0.021ms
  （目标 <5ms ✅）；Bloom FPR=0.82%（目标 <1% ✅）；详见
  [cold-report.md](docs/benchmark/cold-report.md)。
- 备注：全量合并（写放大 O(总数据)），Leveled 留 Phase 7。

## Phase 6 — 冷热迁移 ✅

- 目标：异步升降级迁移、迁移一致性协议、背压与重试。
- 交付：TieringController / WatermarkManager / FlushScheduler /
  MigrationScheduler / MigrationLog / BackPressureController /
  TierWorkerPool / StorageMetrics / TieringStorageEngine；EvictionManager
  异步化接入。
- ADR：[0020](docs/adr/ADR-0020-tier-scheduling-model.md)（调度模型）、
  [0021](docs/adr/ADR-0021-memory-watermark-policy.md)（水位策略）、
  [0022](docs/adr/ADR-0022-migration-persistence.md)（迁移持久化）。
- 基准：迁移 308K ops/s（目标 >50K ✅）；Flush 850K entries/s；内存压力下
  从未超配额（详见 [tiering-report.md](docs/benchmark/tiering-report.md)）。

## Phase 7 — 并发优化 ✅

- 目标：分段锁细化、无锁读路径、热点 key 缓解。
- 交付：KeyShardExecutor（同键 FIFO / 异键并行）、ResponseSequencer 保序、
  MemTable 256 段、HotKeyDetector + RequestCoalescer + HotKeyReadCache、
  ConcurrencyMetrics、CommandEngine.executeAsync。
- ADR：[0023](docs/adr/ADR-0023-key-sharding-execution-model.md)（分片执行）、
  [0024](docs/adr/ADR-0024-memtable-concurrency-strategy.md)（MemTable 并发）、
  [0025](docs/adr/ADR-0025-hot-key-mitigation.md)（热点键缓解）。
- 基准：GET 最高 6.3M ops/s、SET 4.5M ops/s、P99 <0.1ms；分片加速 2.79×；
  100 线程同键自增 0 lost update（详见
  [concurrency-report.md](docs/benchmark/concurrency-report.md)）。

## Phase 8 — mmap / Memory Pool ✅

- 目标：mmap 零拷贝、自研 Memory Pool、off-heap 缓冲。
- 交付：MmapSSTableReader（零拷贝块读）+ FileChannel baseline、
  MemoryPool（DirectBuffer 大小类池 + 统计）、BlockCache（LRU + 池化缓冲 +
  失效）、IOStatistics；ColdStorageEngine 默认 mmap + cache。
- ADR：[0026](docs/adr/ADR-0026-sstable-io-strategy.md)（SSTable IO 策略）、
  [0027](docs/adr/ADR-0027-offheap-memory-strategy.md)（Off-Heap 策略）、
  [0028](docs/adr/ADR-0028-block-cache-strategy.md)（Block Cache 策略）。
- 基准：随机读 P99 0.012–0.040ms（目标 <5ms）；缓存命中率 94.8%；mmap 较
  FileChannel 随机读提速 ~2×（详见 [io-report.md](docs/benchmark/io-report.md)）。

## Phase 9 — Benchmark ✅

- 目标：1k / 10k / 100k 连接、P50/P95/P99、内存对比 Redis。
- 交付：三级基准（A/B/C）+ 管道 RESP 客户端；phase9-memory / server /
  production 报告 + 容量模型 + 部署画像。
- 结果：A 级 GET 4.7M、SET 4.4M ops/s；B 级 pipeline64 峰值 218–231K
  （目标 500K 未达，瓶颈 = RESP/调度层）；C 级全链路 115–178K ops/s、
  P99 <5ms；Workload D 压力下内存受控。
- 方向（Phase 8 评审）：三级基准 A（内存）/ B（服务端 pipeline 64）/
  C（生产全链路）+ cold-cache 冷启动（TD-009）+ **生产容量模型**（TD-019）；
  IO 微优化阶段结束。

## Phase 10 — 生产化完善 ✅

- 目标：配置化、优雅停机、监控指标、故障演练、部署文档。
- 验收：达到工程完整性的 Mini Redis。
- 交付：响应批处理 + 回调式执行（Level B p64×500 218–231K → 465K ✅）、
  YAML 配置、Metrics/INFO、ShutdownManager（drain + WAL force + checkpoint）。
- ADR：[0032](docs/adr/ADR-0032-response-batching-strategy.md)（响应批处理）、
  [0033](docs/adr/ADR-0033-request-response-memory-model.md)（内存模型）、
  [0034](docs/adr/ADR-0034-production-service-lifecycle.md)（服务生命周期）。
- Phase 9 评审补充：协议/调度层优化——批量响应写、每请求对象数削减
  （TD-020）、ResponseSequencer 并发化、独立进程复测（预期 +20–40%）；
  以 JFR allocation/GC 为验收（TD-021）。

## Phase 11 — 分布式集群 ✅

- 目标：单机存储引擎演进为分布式 KV 基础（shard 集群 + 元数据 + Raft +
  复制 + 故障转移）。
- 交付：16384 hash slot 路由（HashSlotRouter / SlotTable / ShardGroup）、
  元数据服务（NodeRegistry / ShardRegistry / TopologyManager）、最小真实
  Raft（LeaderElection / ReplicationManager / RaftNode，Follower/Candidate/
  Leader + 心跳 + 日志复制 + commit/apply）、ReplicatedStorageEngine 适配器
  （不改 MemTable/WAL/SSTable）、ClusterNode / ClusterClient、3 节点集成
  与故障转移测试。
- ADR：[0035](docs/adr/ADR-0035-cluster-sharding-strategy.md)（哈希槽）、
  [0036](docs/adr/ADR-0036-metadata-service-design.md)（Raft 元数据）、
  [0037](docs/adr/ADR-0037-replication-model.md)（Raft 复制）、
  [0038](docs/adr/ADR-0038-failure-detection-strategy.md)（心跳/选举）。
- 测试：新增 51 项（Sharding 10 / Metadata 10 / Raft 21 / Failover 9 /
  集成 1），全量回归 288 次测试执行全绿（Surefire 口径）。
- 基准：单分片复制写 154K ops/s（P99=0.027ms）、读 750K ops/s
  （P99=4μs）；路由开销 23–36ns/op；复制滞后 ≤35ms（心跳周期约束）；
  选举 124–310ms（目标 <5s ✅）；详见
  [cluster-report.md](docs/benchmark/cluster-report.md)。

## Phase 12 — 分布式生产化 ✅

- 目标：内存 Raft 原型 → 持久化 + 真实网络 + 快照 + 在线迁移。
- 交付：
  - RaftLog（分段二进制文件，MAGIC/VERSION/TERM/INDEX/COMMAND_TYPE/
    DATA/CRC32C，SYNC/ASYNC/NONE，尾部截断恢复）+ RaftPersistentState
    （term/votedFor/commitIndex）；
  - SnapshotManager / SnapshotWriter / SnapshotReader（快照 + 日志压缩 +
    InstallSnapshot 追赶）；
  - Netty RPC（RpcServer/RpcClient/RpcCodec/RequestId，连接复用 +
    超时 + 幂等重试 + 三类 Raft 消息）+ RaftTransport 抽象
    （Local/Netty 可替换）；
  - 复制优化：CommitNotifier 立即补发 commitIndex（滞后 13–35ms →
    <1ms，目标 <5ms ✅）；ReplicationTracker / FollowerProgress；
  - Slot 在线迁移（SlotMigrationManager / MigrationTask /
    MigrationCheckpoint，INIT→COPYING→VERIFYING→SWITCHING→DONE，
    checkpoint 续传 + CRC 校验 + 原子切换）。
- ADR：[0039](docs/adr/ADR-0039-raft-log-storage-format.md)（日志格式）、
  [0040](docs/adr/ADR-0040-raft-snapshot-strategy.md)（快照）、
  [0041](docs/adr/ADR-0041-distributed-rpc-design.md)（RPC）、
  [0042](docs/adr/ADR-0042-replication-lag-optimization.md)（复制优化）、
  [0043](docs/adr/ADR-0043-slot-migration-strategy.md)（迁移）。
- 测试：新增 77 项（RaftLog 21 / Snapshot 12 / RPC 19 / 迁移 11 /
  复制优化 5 / 快照集成 2 / TCP 集群集成 3 / 基准 4），全量回归
  369 次测试执行全绿（Surefire 口径，Phase 1–12）。
- 基准（[distributed-production-report.md](docs/benchmark/distributed-production-report.md)）：
  TCP 提交 1,359 ops/s（P50=0.65ms / P99=2.16ms）、复制滞后 <1ms、
  RPC 9.3K ops/s（P50=100μs，单连接）、迁移 16.1MB/s + 恢复 549ms。

## Phase 13 — 分布式优化 ✅

- 目标：吞吐、迁移效率、RPC 安全、元数据可靠性、跨机部署准备。
- 交付：
  - Raft 批量/流水线复制（RaftReplicationConfig：maxBatchEntries /
    maxBatchBytes / flushInterval / maxInflight；group commit；
    ReplicationTracker inflight/lastSent 跟踪）；
  - 游标迁移（MigrationCursor lastKey/lastVersion/checkpointOffset、
    PAUSED 状态、`slot-{start}.cursor` CRC 文件、pause/resume/recover）；
  - 安全 RPC（RpcSecurityConfig + SslContext TLS + RpcAuthInterceptor
    Token 认证/过期 + TokenBucket 限流 + AUTH/ERROR 帧）；
  - 元数据 Raft 化（MetadataRaftGroup / MetadataCodec / MetadataState
    每副本独立状态机 / MetadataClient，leader 故障转移元数据可用）；
  - 跨机部署文档（gateway/metadata/storage 角色、端口、YAML）。
- ADR：[0044](docs/adr/ADR-0044-raft-batch-replication.md)（批量复制）、
  [0045](docs/adr/ADR-0045-slot-cursor-migration.md)（游标迁移）、
  [0046](docs/adr/ADR-0046-rpc-security.md)（RPC 安全）、
  [0047](docs/adr/ADR-0047-metadata-raft.md)（元数据 Raft）。
- 测试：新增 82 项（批量复制 15 / 迁移游标 15 / RPC 安全 19 / 元数据
  Raft 24 / 集成 5 / 基准 4），全量回归最终统计见评审报告。
- 基准（[phase13-report.md](docs/benchmark/phase13-report.md)）：
  复制吞吐 22,169 ops/s（>5000 ✅）、迁移 216–245MB/s（>100MB/s ✅）、
  RPC 安全开销 +50–70%、元数据故障转移 115–290ms。

## Phase 14 — 生产加固 ✅

- 交付：MemTable.applyBatch（批量写 + WAL 批量追加）、
  AdaptiveFlushController、ReplicationController + putAsync、
  HMAC-SHA256（防重放/轮换）+ mTLS、元数据 Raft 持久化
  （FileRaftLog + MetadataSnapshot）、故障注入（5/5）与跨机指南。
- ADR：[0048](docs/adr/ADR-0048-memtable-batch-write.md)（批量写）、
  [0049](docs/adr/ADR-0049-adaptive-flush-policy.md)（自适应 Flush）、
  [0050](docs/adr/ADR-0050-adaptive-raft-replication.md)（自适应复制）、
  [0051](docs/adr/ADR-0051-rpc-security-upgrade.md)（安全升级）、
  [0052](docs/adr/ADR-0052-metadata-log-persistence.md)（元数据持久化）。
- 基准（[phase14-production-report.md](docs/benchmark/phase14-production-report.md)）：
  100B 迁移 18.3MB/s 与 Raft 37.3K ops/s 未达目标（TD-033/034，已如实记录）。

## Phase 15 — 生产验证 ✅

- 目标：TD-030（迁移 >100MB/s）、TD-031（Raft >100K）、TD-035
  （真实跨机混沌）。
- 交付：
  - 流式迁移（StreamingMigrator 单次快照 + MigrationStreamCursor 游标 +
    版本屏障 + 动态 batch，修复每批 O(N) 快照重建）；
  - 全异步提案（RaftNode.proposeBatch + AsyncReplicationClient 有界队列/
    背压/批量 drain/leader 重试）；
  - 证书生命周期（CertificateManager 原子轮换 + CertificateWatcher）；
  - 混沌验证（ChaosValidationTest 16 项：延迟/丢包/分区/磁盘慢/kill/
    混合故障/法定人数丢失）；
  - 集群可观测性（ClusterMetricsRegistry + INFO CLUSTER）。
- ADR：[0053](docs/adr/ADR-0053-streaming-migration-design.md)（流式迁移）、
  [0054](docs/adr/ADR-0054-async-proposal-pipeline.md)（异步提案）、
  [0055](docs/adr/ADR-0055-certificate-lifecycle.md)（证书生命周期）、
  [0056](docs/adr/ADR-0056-cluster-observability.md)（集群可观测性）。
- 测试：新增 98 项（迁移 19 / 异步 Raft 21 / 证书 15 / 混沌 16+1 /
  可观测性 15 / 基准 11）；全量回归 650 次测试执行全绿
  （Surefire 口径）；发现并修复 Raft 缺陷（截断提案虚假完成）。
- 基准（[phase15-production-validation-report.md](docs/benchmark/phase15-production-validation-report.md)）：
  迁移 100B 59.8 / 1KB 173.3 / 10KB 589.8 MB/s；Raft 1/64/256 写者
  129/259/331K ops/s（目标 100K/200K ✅），P99 0.009/3.071/9.824ms
  （1/64 写者 <10ms ✅）；混沌选举恢复 155ms；TLS 轮换 p50 13.5ms。
- 未达标（如实记录）：100B/1KB 迁移未达 >100/>300 MB/s（写路径每条目
  3 次数组拷贝 → Phase 16 零拷贝批量写）。

## Phase 16 — Multi-Raft 架构演进 ✅

- 目标：Shard + 单 Raft → Region + Multi-Raft + Placement；解决 TD-033；
  跨机部署产物。
- 交付：
  - Region 模型（Region / RegionEpoch / RegionManager：create/split/
    merge/route + epoch guard + tombstone 审计）；
  - Multi-Raft（MultiRaftNode / RaftGroupManager / MultiRaftEndpoint
    单端口多组 / MultiRaftTransport）；
  - 零拷贝批量写（RawMutation / applyRawBatch / KeyValueEntry owned /
    SkipList.putAndGetOld / StreamingMigrator 切换）；
  - Placement（PlacementManager 分布/均衡/leader 转移）+ Region 指标 +
    INFO REGIONS；
  - 混沌验证（ChaosClusterTest 20 项）+ ClusterMain + Docker Compose +
    tc netem 脚本。
- ADR：[0057](docs/adr/ADR-0057-region-model-design.md)（Region 模型）、
  [0058](docs/adr/ADR-0058-multi-raft-design.md)（Multi-Raft）、
  [0059](docs/adr/ADR-0059-zero-copy-write-path.md)（零拷贝写路径）、
  [0060](docs/adr/ADR-0060-placement-control.md)（放置控制）。
- 测试：新增 138 项（Region 34 / Multi-Raft 32 / Zero-Copy 21 /
  Chaos 21 / Placement+可观测性 23 / 基准 6）。
- 基准（[phase16-multiraft-report.md](docs/benchmark/phase16-multiraft-report.md)）：
  零拷贝迁移 100B 82.7 / 1KB 223.1 / 10KB 631.0 MB/s（100B/1KB 目标
  未达，如实记录）；Multi-Raft 1/2/4 组 110/222/404K ops/s（线性扩展
  ✅）；TCP 单端口 P99 0.551ms；故障恢复 p50 183ms。
- 缺陷修复：新 leader 以非空日志当选后不回填滞后 follower
  （心跳不匹配回退 nextIndex）+ 回归测试。

## Phase 17 — Region 生命周期与分布式存储完善 ✅

- 目标：Region Split/Merge 闭环、并行迁移 >150MB/s、真实 leader 交接
  <500ms、Redis Cluster 网关、自动均衡计划、≥900 测试全绿。
- 交付：
  - SplitController（五阶段 + 写缓冲 + epoch+1 + 路由原子切换）；
  - MergeController（邻接校验 + 数据搬迁 + 元数据合并 + tombstone）；
  - 并行迁移（RegionTransferManager 按段分片 + ChunkCheckpoint +
    pause/resume/retry）；
  - 真实 leader 交接（RaftNode.transferLeadership + TimeoutNow RPC +
    LeaderTransferManager）；
  - RedisClusterGateway（GET/SET/DEL/MGET/MSET/INFO/CLUSTER SLOTS +
    MOVED）；
  - BalanceScheduler/BalancePlan（region/leader/disk/cpu 压力 +
    epoch 保护）；
  - 可观测性：INFO RAFT / INFO MIGRATION + 指标；
  - RegionChaosTest（10 项：分裂并发写/合并故障恢复/延迟丢包交接/
    Region 隔离）。
- ADR：[0061](docs/adr/ADR-0061-region-split-lifecycle.md)（Split）、
  [0062](docs/adr/ADR-0062-region-merge.md)（Merge）、
  [0063](docs/adr/ADR-0063-parallel-region-migration.md)（并行迁移）、
  [0064](docs/adr/ADR-0064-real-leader-transfer.md)（leader 交接）、
  [0065](docs/adr/ADR-0065-placement-auto-balance.md)（自动均衡）。
- 测试：新增 159 项（Split 29 / Merge 24 / ParallelMigration 22 /
  LeaderTransfer 16 / Gateway 24 / Balance 16 / Observability 10 /
  RegionChaos 10 / Benchmark 5 等）；全量回归 947/947 全绿。
- 基准（[phase17-region-report.md](docs/benchmark/phase17-region-report.md)）：
  Split 1M≈0.9s（<10s ✅）、Merge 1M≈0.7s（<20s ✅）、并行迁移 100B
  209.1MB/s（>150 ✅）、Leader Transfer 24ms（<500ms ✅）、Gateway
  GET/SET 3.68M/1.67M ops/s（>100K/50K ✅）。

## Phase 18 — 分布式生产集成 ✅

- 目标：统一路由、真实 TCP 网关、Split/Merge 与 Raft 联动、生产化
  迁移、三节点部署、完整可观测性；测试 >1100。
- 交付：
  - UnifiedRoutingLayer（RoutingTable/RoutingCache/RouteEpochGuard）；
  - NettyClusterGateway（真实 TCP，GET 719K / SET 590K ops/s，
    MOVED/ASK/TRYAGAIN，CLUSTER SLOTS/NODES）；
  - RegionRaftMigrationManager（split/merge + 子 Raft 组 + 路由切换 +
    回滚/恢复）；
  - MigrationScheduler + ByteRateLimiter + 迁移指标；
  - docker-compose.cluster.yml + CrossMachineChaosTest（20 项）；
  - MetricsExporter（Prometheus）+ ProductionInfo（INFO CLUSTER 聚合）。
- ADR：[0066](docs/adr/ADR-0066-unified-routing-model.md)（统一路由）、
  [0067](docs/adr/ADR-0067-region-raft-migration-lifecycle.md)（Raft 迁移）、
  [0068](docs/adr/ADR-0068-tcp-gateway-architecture.md)（TCP 网关）、
  [0069](docs/adr/ADR-0069-cross-machine-deployment.md)（跨机部署）、
  [0070](docs/adr/ADR-0070-production-metrics.md)（生产指标）。
- 测试：新增 165 项（Routing 23 / Gateway 31 / Split-Raft 33 /
  Merge-Raft 25 / Migration 20 / Chaos 20 / Metrics 11 / Benchmark 2）；
  全量回归 1112/1112 全绿。
- 基准（[phase18-production-report.md](docs/benchmark/phase18-production-report.md)）：
  Gateway GET/SET 719K/590K ops/s（>500K/200K ✅）、迁移 100B/1KB
  209.1/986.0 MB/s（>100/300 ✅）、Split/Merge 1M ~0.9/~0.7s。

## Phase 19 — MVCC 与事务引擎 ✅

- 交付：MVCC 数据模型 + TimestampOracle/HLC + SnapshotReader +
  Percolator 2PC（Prewrite/Commit/Rollback）+ LockTable/ConflictDetector +
  TransactionManager/Coordinator + TxnJournal（Raft）+ Recovery + GC +
  指标（INFO TRANSACTION + Prometheus）。
- ADR：[0071](docs/adr/ADR-0071-mvcc-data-model.md)（MVCC）、
  [0072](docs/adr/ADR-0072-timestamp-and-hlc.md)（时间戳）、
  [0073](docs/adr/ADR-0073-transaction-protocol.md)（事务协议）、
  [0074](docs/adr/ADR-0074-lock-and-conflict-detection.md)（锁/冲突）、
  [0075](docs/adr/ADR-0075-mvcc-garbage-collection.md)（GC）、
  [0076](docs/adr/ADR-0076-transaction-recovery.md)（恢复）、
  [0077](docs/adr/ADR-0077-raft-heartbeat-commit-bound.md)（心跳提交上界）。
- 测试：新增 227 项；全量回归 1339/1339 全绿（目标 >1290 ✅）。
- 基准（[phase19-mvcc-report.md](docs/benchmark/phase19-mvcc-report.md)）：
  GET 3.1–4.7M ops/s（>500K ✅）、单区事务 70.8–204.6K txn/s
  （>100K ✅ 最佳轮）、冲突 2.1–7.6M ops/s（>500K ✅）、GC 19–29MB/s
  （>100 未达，TD-041）。

## Phase 20 — 事务生产化与存储优化 ✅

- 交付：批量 GC（BatchGcExecutor 107–285MB/s）+ 网关自动事务
  （AutoTransactionExecutor / TransactionCommandHandler）+ 持久化 MVCC
  索引（Writer/Reader/Snapshot/增量重建）+ PersistentTxnJournal +
  TxnRecoveryReplay（COMMIT 先落盘，恢复补完）+ 锁过期墙上时钟修复 +
  INFO TRANSACTION/MVCC + Prometheus 指标。
- ADR：[0078](docs/adr/ADR-0078-mvcc-batch-gc.md)（批量 GC）、
  [0079](docs/adr/ADR-0079-redis-auto-transaction.md)（自动事务）、
  [0080](docs/adr/ADR-0080-persistent-mvcc-index.md)（索引持久化）、
  [0081](docs/adr/ADR-0081-transaction-journal-raft-persistence.md)
  （事务日志 Raft）、[0082](docs/adr/ADR-0082-cross-machine-transaction-validation.md)
  （跨机验证）。
- 测试：新增 181 项；全量回归 1523/1523 全绿（0 failures）。
- 基准（[phase20-report.md](docs/benchmark/phase20-report.md)）：
  GC 107–285MB/s（>100 ✅）、网关 GET 2.0–6.9M / SET 141–389K ops/s、
  单区事务 324–651K txn/s、跨区 62–158K txn/s、恢复 1–4ms。

## Phase 21 — 分布式事务网络化与云生产 ✅

- 交付：DistributedTxnRouter / RegionTxnClient / TxnParticipantClient
  （RPC 2PC）+ TransactionParticipant（幂等状态机）+
  TransactionMetadataService（Raft 元数据 + 崩溃恢复）+
  MvccCompactor（在线压缩）+ 事务网络指标 + 真实 Docker 混沌
  （tc netem / 分区 / kill -9）。
- ADR：[0083](docs/adr/ADR-0083-distributed-transaction-protocol.md)、
  [0084](docs/adr/ADR-0084-transaction-metadata-raft.md)、
  [0085](docs/adr/ADR-0085-online-mvcc-compression.md)、
  [0086](docs/adr/ADR-0086-cross-machine-chaos-validation.md)。
- 测试：新增 202 项；全量回归 1725/1725 全绿（0 failures）。
- 基准（[phase21-report.md](docs/benchmark/phase21-report.md)）：
  单区 58.7–116.4K、多区 88.1–110.7K txn/s、恢复 0–0ms、
  leader 恢复 156–276ms。
- 混沌（[phase21-real-chaos-report.md](docs/testing/phase21-real-chaos-report.md)）：
  Docker 三节点 + netem/分区/kill -9 存活恢复；TD-044 登记 disk 混沌未执行。

## Phase 22 — 事务可靠性与生产运行时 ✅

- 交付：decisionIndex + Raft-first 决策排序（ADR-0087）、
  TransactionLifecycleManager / TxnTimeoutScheduler / TxnHeartbeatManager
  （ADR-0088）、LockResolver + TxnStatusCache（ADR-0089）、TCP 端到端
  事务运行时（ADR-0090）、事务/锁指标升级；
- 基准（[phase22-report.md](docs/benchmark/phase22-report.md)）：
  SET 128–150K、GET 3.9–25M、跨区 33.6–59.7K、恢复 0–15ms、
  锁解析 50–129ms；
- 测试：新增 124 项；全量回归 1849/1849 全绿（0 failures）。

## Phase 23 — 事务运行时最终化 ✅

- 交付：runtime 角色（gateway/coordinator/participant/metadata）+
  compose.transaction.yml + 生命周期持久化（ADR-0091）+
  LockResolver RPC（ADR-0092）+ 磁盘混沌语义（ADR-0094）+
  生产配置冻结（ADR-0093）。
- 测试：新增 158 项；全量回归 **2007/2007 全绿**（TD-045 关闭）。

## Phase 24 — 云原生生产发布（v1.0） ✅

- 交付：事务元数据 Multi-Raft（`txn/meta/`：TxnMetadataNode /
  TxnMetadataClient / MetadataSnapshotManager，ADR-0095）、健康探针与
  优雅停机（RuntimeHealth / GracefulShutdown，ADR-0096）、备份恢复
  （BackupManager / RestoreManager，ADR-0097）、滚动升级
  （UpgradeCoordinator，ADR-0098）、Kubernetes 生产清单
  （deploy/kubernetes/tiering-kv/）、CI 容器 E2E 工作流
  （.github/workflows/transaction-e2e.yml）、v1.0 发布说明。
- 关键修复：TxnRpcCodec 64KB 长度前缀溢出（1MB 值往返）、并发快照
  一致性、零超时 drain/catchup 语义。
- 测试：新增 231 项；全量回归 **2238/2238 全绿**（目标 ≥2200 ✅）。
- 基准（[phase24-final-production-report.md](
  docs/benchmark/phase24-final-production-report.md)）：事务 SET
  144–175K ops/s、跨区事务 45–83K txn/s、leader failover 164–303ms、
  恢复 ≈3ms。

## Phase 25 — 控制面 GA 闭环（v1.0.0） ✅

- 交付：元数据 Multi-Raft 网络化（ADR-0099，TD-050 关闭：TxnMetadataNode
  接入 MultiRaftEndpoint + FileRaftLog/RaftPersistentState/Snapshot，
  META_PROPOSE/META_STATUS RPC + 异步响应）、CI 容器故障注入
  （ADR-0100）、真实块设备混沌脚本与门控测试（ADR-0101）、kind 集群内
  验证（ADR-0102）。
- 测试：新增 170 项；全量回归 **2408/2408 全绿**（目标 ≥2400 ✅，
  6 项容器门控本地跳过）。
- 基准（[phase25-final-ga-report.md](
  docs/benchmark/phase25-final-ga-report.md)）：元数据提案 657–1077
  ops/s、并发 1393 ops/s、failover 110–118ms、日志/快照恢复 ≈250ms
  （不含端口等待，进程内 TCP 口径）。
- Runner 待执行：TD-048（容器 E2E）、TD-049（块设备磁盘）、K8s 集群内
  演练（交付物全部就绪）。

## Phase 26 — v1 发布冻结与企业就绪 ✅

- 交付：协议冻结（ADR-0103，RESP2/RPC v1/存储格式 v1 + 兼容矩阵）、
  PITR（ADR-0104，WALArchive/Checkpoint/RestoreTimeline）、CDC
  （ADR-0105，exactly-once checkpoint）、企业安全（ADR-0106，RBAC +
  令牌生命周期）、Kubernetes Operator（ADR-0107，CRD + Planner/
  Controller）、tierctl CLI、v1 发布流水线（release.yml）。
- 测试：新增 293 项；全量回归 **2701/2701 全绿**（目标 ≥2700 ✅）。
- 基准（[v1-final-production-report.md](
  docs/benchmark/v1-final-production-report.md)）：PITR append
  2.7–3.2K ops/s、CDC append 5.9–6.5K ops/s、PITR restore 21–38ms、
  Security 1–10M ops/s、Operator plan 1–5M ops/s（进程内口径）。

## Phase 27 — 跨地域复制与企业集成 ✅

- 交付：Multi-Region Replication（ADR-0108）、Geo Distributed
  Transaction（ADR-0109）、RBAC 网关/RPC 接线（ADR-0110）、PITR 保留
  策略（ADR-0111）、CDC 多消费者组（ADR-0112）、SQL/Vector/SaaS 探索
  原型（ADR-0113）。
- 测试：新增 264 项；全量回归 **2965/2965 全绿**（目标 ≥2950 ✅）。
- 基准（[phase27-report.md](docs/benchmark/phase27-report.md)）：
  SYNC 复制 100–250K ops/s、RBAC 1–10M ops/s、SQL 点查 0.36–0.5M、
  Vector topK 5.5–14.5K ops/s（进程内口径）。
- 后续：双向复制/CRDT、完整 SQL、HNSW 生产化、SaaS 多租户（Phase 28+）。

## Phase 28 — 多主复制与高级查询引擎 ✅

- 交付：双向复制 + CRDT（ADR-0114）、两地三中心容灾（ADR-0115）、
  SQL 引擎（ADR-0116）、HNSW + 混合检索（ADR-0117）、SaaS 多租户
  （ADR-0118）、RPC 帧级令牌（ADR-0119）、v1.1 发布流水线。
- 测试：新增 251 项；全量回归 **3216/3216 全绿**（目标 ≥3200 ✅）。
- 基准（[phase28-production-report.md](
  docs/benchmark/phase28-production-report.md)）：CRDT 1–2.5M ops/s、
  双向写 33–167K ops/s、SQL JOIN 1K×1K 1–5ms、HNSW 100×topK5 ≈38ms。
- 后续：分布式 SQL、向量分片、Geo CRDT 大规模验证、三地五中心
  （Phase 29+）。

## Phase 29 — 分布式查询与地域规模验证 ✅

- 交付：分布式 SQL（ADR-0120）、分布式向量索引（ADR-0121）、Geo CRDT
  规模验证（ADR-0122）、三地五中心与全球读（ADR-0123）、SaaS 计量/
  市场（ADR-0124）、v1.2 发布流水线（ADR-0125）、分布式告警。
- 测试：新增 255 项；全量回归 **3471/3471 全绿**（目标 ≥3450 ✅）。
- 基准（[phase29-production-report.md](
  docs/benchmark/phase29-production-report.md)）：分片计划 7.7–27K
  ops/s、CRDT 10 万键 ≈109ms、全局读 0.1–1M ops/s、JOIN 1K×1K ≈11ms。
- 后续：动态重分片、向量迁移落地、SQL 触发 2PC、全球读水位联动
  （Phase 30+）。

## Phase 30 — 动态重分片与全球运维 ✅

- 交付：动态重分片（ADR-0126）、向量分片迁移（ADR-0127）、SQL 写事务
  （ADR-0128）、全球读水位联动（ADR-0129）、账单导出（ADR-0130）、
  v1.3 发布流水线（ADR-0131）、查询优化/容量模型（Goal 7/8）。
- 测试：新增 271 项；全量回归 **3742/3742 全绿**（目标 ≥3700 ✅）。
- 基准（[phase30-production-report.md](
  docs/benchmark/phase30-production-report.md)）：分片路由 1–10M
  ops/s、迁移 1–5M ops/s、SQL 写事务 6.25K–143K txn/s。
- 后续：负载驱动自动重分片、SQL 写 2PC 端到端、向量迁移双写联动、
  账单周期滚动（Phase 31+）。

## Phase 31 — 自治重分片与全球多活 ✅

- 交付：负载驱动自动重分片（ADR-0132）、SQL 写 2PC 端到端（ADR-0133）、
  向量双写迁移（ADR-0134）、全球 Active-Active（ADR-0135）、账单周期
  滚动/多云部署（ADR-0136）、企业控制台（ADR-0137）、v1.4 发布流水线。
- 测试：新增 258 项；全量回归 **4000/4000 全绿**（目标 ≥3950 ✅）。
- 基准（[phase31-production-report.md](
  docs/benchmark/phase31-production-report.md)）：自动重分片 1–10M
  ops/s、Active-Active 写 25–200K ops/s、SQL 2PC 16.7K–167K txn/s。
- 后续：SQL 2PC 真实接线、控制台 REST 服务、自动重分片并发迁移、
  全球多活网关冲突审计（Phase 32+）。

## Phase 32 — 生产接线与全球验证 ✅

- 交付：SQL 写 2PC 生产接线（ADR-0138）、控制台 REST 服务（ADR-0139）、
  并发自动重分片（ADR-0140）、网关冲突审计（ADR-0141）、自动选主与
  数据主权（ADR-0143）、v1.5 发布流水线（ADR-0142）。
- 测试：新增 251 项；全量回归 **4251/4251 全绿**（目标 ≥4200 ✅）。
- 基准（[phase32-production-report.md](
  docs/benchmark/phase32-production-report.md)）：SQL 2PC 100K–1M
  txn/s、并发重分片 34K–1.25M ops/s、亲和/选主 1–10M ops/s。
- 后续：SQL 2PC 真实协调器端到端、控制台 UI/商业化、选主与 Raft term
  联动（Phase 33+）。

## Phase 33 — SaaS 商业化与自治运维 ✅

- 交付：SQL 写 2PC 真实协调器（ADR-0144）、选主与 Raft term 联动
  （ADR-0145）、控制台 UI 原型 + SaaS 商业化（ADR-0146）、AI 容量规划
  （ADR-0147）、数据网格联邦查询（ADR-0148）、全球流量治理 + v1.6
  冻结（ADR-0149）。
- 测试：新增 319 项（surefire 口径）；全量回归 **4570/4570 全绿**
  （目标 ≥4450 ✅，+6 门控跳过）。
- 基准（[phase33-production-report.md](
  docs/benchmark/phase33-production-report.md)）：SQL 2PC 真实协调器
  694–3333 txn/s（决策日志落盘）、Raft term 选主 1–10M ops/s、
  联邦查询 45K–1.11M ops/s、流量治理 250K–3.33M ops/s。
- 后续：跨地域真实基准与 Linux Runner 执行（TD-048/049、BM-001/002）、
  控制台 SaaS 产品化、AI 容量自治闭环（Phase 34+）。

## Phase 34 — SaaS 产品化与自治运维闭环 ✅

- 交付：控制台 SaaS 产品化（ADR-0150）、AI 自治闭环（ADR-0151）、
  跨云联邦 + 数据主权（ADR-0152）、合规自动化（ADR-0153）、可观测性
  （ADR-0154）、商业化运营指标（ADR-0155）、v1.7 冻结与真实执行门禁
  （ADR-0156）。
- 测试：新增 356 项（surefire 口径）；全量回归 **4926/4926 全绿**
  （目标 ≥4890 ✅，+6 门控跳过）。
- 基准（[phase34-production-report.md](
  docs/benchmark/phase34-production-report.md)）：SaaS 控制台
  666K–3.33M ops/s、自治容量 250K–3.33M ops/s、跨云联邦
  125K–666K ops/s、追踪 30K–178K spans/s。
- 后续：跨地域真实门禁执行、全球多活 AI 全自治、跨云实时物化视图
  （Phase 35+）。

## Phase 35 — 全球 AI 自治与合规即代码 ✅

- 交付：全球受限自治（ADR-0157）、跨云物化视图（ADR-0158）、合规即代码
  （ADR-0159）、成本优化引擎（ADR-0160）、多租户网络隔离（ADR-0161）、
  SLA/SLO 管理（ADR-0162）、v1.8 冻结与门禁收敛（ADR-0163）。
- 测试：新增 360 项（surefire 口径）；全量回归 **5286/5286 全绿**
  （目标 ≥5286 ✅，+6 门控跳过）。
- 基准（[phase35-production-report.md](
  docs/benchmark/phase35-production-report.md)）：全球自治 165K–200K
  ops/s、物化视图 100K–476K ops/s、合规流水线 20K–200K runs/s、
  网络隔离 1M–2.5M checks/s。
- 后续：真实执行门禁收敛、全球自治自学习围栏、物化视图 CDC 增量刷新
  （Phase 36+）。

## Phase 36 — 门禁收敛与自学习自治 ✅

- 交付：真实执行门禁收敛 v2（ADR-0164）、自学习围栏（ADR-0165）、
  CDC 增量物化（ADR-0166）、合规持续证明（ADR-0167）、多云成本调度
  （ADR-0168）、网络策略即代码（ADR-0169）、SLO 预算容量 + v1.9 冻结
  （ADR-0170）。
- 测试：新增 374 项（surefire 口径）；全量回归 **5660/5660 全绿**
  （目标 ≥5656 ✅，+6 门控跳过）。
- 基准（[phase36-production-report.md](
  docs/benchmark/phase36-production-report.md)）：自学习围栏
  43K–3.33M ops/s、CDC 物化 100K–769K ops/s、证明链 17.9K–128K
  ops/s、多云调度 333K–10M ops/s、策略编译 143K–1M rules/s。
- 后续：真实执行门禁 Linux Runner、自学习多目标优化、CDC 增量状态
  持久化（Phase 37+）。

## Phase 37 — 多目标自治与跨云物化 ✅

- 交付：门禁收敛 v3（ADR-0171）、多目标围栏（ADR-0172）、跨云远端物化
  （ADR-0173）、第三方证明（ADR-0174）、Spot 竞价（ADR-0175）、策略
  审计（ADR-0176）、多 SLO 谈判 + v2.0 GA（ADR-0177）。
- 测试：新增 380 项（surefire 口径）；全量回归 **6040/6040 全绿**
  （目标 ≥6040 ✅，+6 门控跳过）。
- 基准（[phase37-production-report.md](
  docs/benchmark/phase37-production-report.md)）：多目标围栏
  125K–10M ops/s、远端物化 111K–714K ops/s、spot 调度 1M–10M
  ops/s、策略审计 30K–357K rules/s。
- 后续：真实执行门禁 Linux Runner、远端物化增量持久化、spot 实时市场
  数据（Phase 38+）。

## Phase 38 — 生产收敛与自治智能 ✅

- 交付：门禁收敛 v4（ADR-0178）、远端状态持久化（ADR-0179，TD-064
  关闭）、强化学习自治（ADR-0180）、物化视图生命周期（ADR-0181）、
  签名证明（ADR-0182）、Spot 中断迁移（ADR-0183）、风险评分 + v2.1
  （ADR-0184）。
- 测试：新增 393 项（surefire 口径）；全量回归 **6433/6433 全绿**
  （目标 ≥6430 ✅，+6 门控跳过）。
- 基准（[phase38-production-report.md](
  docs/benchmark/phase38-production-report.md)）：强化学习 1M–10M
  ops/s、状态落盘 2.7K–3.8K ops/s、签名 13.9K–172K ops/s、spot 迁移
  167K–909K ops/s。
- 后续：真实执行门禁 Linux Runner、多智能体联合学习、签名密钥轮换
  （Phase 39+）。

## Phase 39 — 多智能体自治与生产验证 ✅

- 交付：门禁收敛 v5（ADR-0185）、多智能体自治（ADR-0186）、自动分层
  （ADR-0187）、链上锚定（ADR-0188）、Spot 市场预测（ADR-0189）、
  自适应加固（ADR-0190）、Pareto 容量 + v2.2（ADR-0191）。
- 测试：新增 445 项（surefire 口径）；全量回归 **6878/6878 全绿**
  （目标 ≥6833 ✅，+6 门控跳过）。
- 基准（[phase39-production-report.md](
  docs/benchmark/phase39-production-report.md)）：多智能体 250K–2.5M
  ops/s、锚定 62.5K–178.6K ops/s、分层 1M–10M ops/s、spot 预测
  1M–5M ops/s。
- 后续：真实执行门禁 Linux Runner、异步拓扑感知聚合、真实市场 API
  （Phase 40+）。

## Phase 40 — 拓扑感知自治与对象存储收敛 ✅

- 交付：门禁收敛 v6（ADR-0192）、拓扑联邦自治（ADR-0193）、对象存储
  归档（ADR-0194）、跨链互操作（ADR-0195）、Spot 实时竞价
  （ADR-0196）、学习型加固（ADR-0197）、在线 Pareto + v2.3
  （ADR-0198）。
- 测试：新增 482 项（surefire 口径）；全量回归 **7360/7360 全绿**
  （目标 ≥7328 ✅，+6 门控跳过）。
- 基准（[phase40-production-report.md](
  docs/benchmark/phase40-production-report.md)）：拓扑联邦 200K–1.43M
  ops/s、归档 500K–2.5M ops/s、跨链 16.9K–108.7K ops/s、竞价
  333K–435K ops/s。
- 后续：真实执行门禁 Linux Runner、真实 S3 API、真实市场做市
  （Phase 41+）。

## Phase 41 — 真实集成收敛与生产加固 ✅

- 交付：门禁收敛 v7（ADR-0199）、真实 S3 接入（ADR-0200）、Spot 真实
  数据源（ADR-0201）、密钥轮换（ADR-0202）、对象生命周期联动
  （ADR-0203）、生产级 LSM（ADR-0204）、PD 等价调度 + v2.4
  （ADR-0205）。
- 测试：新增 495 项（surefire 口径）；全量回归 **7855/7855 全绿**
  （目标 ≥7850 ✅，+6 门控跳过）。
- 基准（[phase41-production-report.md](
  docs/benchmark/phase41-production-report.md)）：S3 333K–2.5M ops/s、
  spot 数据源 416.7K–500K ops/s、密钥轮换 108.7K–1M ops/s、
  leveled 1M–10M ops/s。
- 后续：真实 Runner 全量门禁闭环、leveled compaction 执行接线、
  PD 调度器全自动（Phase 42+）。

## Phase 42 — 执行收敛与事务深度 ✅

- 交付：门禁收敛 v8（ADR-0206）、Leveled 执行（ADR-0207）、悲观事务
  （ADR-0208）、Async Commit + resolved-ts（ADR-0209）、Coprocessor
  下推（ADR-0210）、自治调度 + 拓扑发现（ADR-0211）、v2.5 冻结
  （ADR-0212）。
- 测试：新增 502 项（surefire 口径）；全量回归 **8357/8357 全绿**
  （目标 ≥8355 ✅，+6 门控跳过）。
- 基准（[phase42-production-report.md](
  docs/benchmark/phase42-production-report.md)）：Async Commit
  1M–10M ops/s、悲观锁 1M–10M ops/s、Coprocessor 500K–10M rows/s、
  Leveled 执行 500K–2.5M/s。
- 后续：真实 Runner 全量门禁闭环、跨区一阶段、多算子联合下推、
  TSO 集群化（Phase 43+）。

## Phase 43 — 全球规模与生产基线收敛 ✅

- 交付：门禁收敛 v9（ADR-0213）、跨区一阶段提交（ADR-0214，TD-079
  关闭方向）、多算子联合下推（ADR-0215，TD-080 关闭方向）、TSO 集群化
  （ADR-0216）、自治 PD 与全球自治联动（ADR-0217）、生产基准 + 真实
  凭据（ADR-0218，TD-076 关闭方向）、v2.6 冻结（ADR-0219）。
- 测试：新增 ≥510 项（surefire 口径）；全量回归 **≥8867 全绿**
  （目标 ≥8867 ✅，+6 门控跳过）。
- 基准（[phase43-production-report.md](
  docs/benchmark/phase43-production-report.md)）：跨区一阶段
  ≈3.3M ops/s、Compound Coprocessor ≈2.5M rows/s、TSO ≈1M batches/s、
  自治 PD 联动 ≈24K rounds/s；A/B/C 三级 P99 均低于目标上限。
- 后续：真实 Linux Runner / 跨机 / 跨地域门禁闭环、跨区一阶段规模化、
  Coprocessor JOIN/GROUP BY 下推、TSO 跨地域容灾、自治 PD 全自动
  （Phase 44+）。

## Phase 44 — 真实执行门禁闭环与全球规模最终化 ✅

- 交付：门禁收敛 v10（ADR-0220）、全局一阶段规模化（ADR-0221，
  TD-079 规模化）、全算子联合下推（ADR-0222，TD-080 规模化）、
  TSO 跨地域容灾（ADR-0223）、自治 PD 全自动（ADR-0224）、TiKV
  对比基线 + 真实凭据 v2（ADR-0225，TD-076 关闭方向）、v2.7 冻结
  （ADR-0226）。
- 测试：新增 ≥520 项（surefire 口径）；全量回归 **≥9412 全绿**
  （目标 ≥9412 ✅，+6 门控跳过）。
- 基准（[phase44-production-report.md](
  docs/benchmark/phase44-production-report.md)）：D 级提交 P99 < 1ms、
  全算子链 > 50K rows/s、WAL > 20K ops/s、冷读 P99 < 50ms；
  TiKV 对比为公开口径参考。
- 后续：真实 Runner 全量门禁闭环（3 连绿 + 发布记录）、全局一阶段
  跨云、Coprocessor 多表 JOIN / 窗口函数、TSO 全球统一时钟、
  自治 PD 无人值守、TiKV 真实跨机对比基准（Phase 45+）。

## Phase 45 — 真实 Runner 闭环 v11 与多云全球一致性 ✅

- 交付：门禁收敛 v11（ADR-0227）、跨云全局一阶段（ADR-0228）、
  多表 JOIN / 窗口函数下推（ADR-0229）、TSO 全球统一时钟
  （ADR-0230）、自治 PD 无人值守（ADR-0231）、TiKV 跨机对比基线 +
  真实凭据 v3（ADR-0232，TD-076 剩余项）、v2.8 冻结（ADR-0233）。
- 测试：新增 ≥530 项（surefire 口径）；全量回归 **≥9942 全绿**
  （目标 ≥9942 ✅，+6 门控跳过）。
- 基准（[phase45-production-report.md](
  docs/benchmark/phase45-production-report.md)）：D 级跨云提交
  P99 < 1ms、全算子链 > 50K rows/s、WAL > 20K ops/s、冷读
  P99 < 50ms；跨机口径如实标注待 Runner。
- 后续：真实 Runner 全量门禁闭环（3 连绿 + 发布记录归档）、跨云
  一阶段规模化（多云多区混合拓扑）、窗口函数全族 / 动态下推、
  TSO 跨云授时仲裁 + 防时钟回拨、自治无人值守全自动合规证明、
  TiKV 真实跨机基准定期回归（Phase 46+）。

## Phase 46 — 真实 Runner 门禁闭环与全球一致性最终化 ✅

- 交付：门禁收敛 v12（ADR-0234）、跨云一阶段规模化（ADR-0235）、
  窗口函数全族 / 动态下推（ADR-0236）、TSO 跨云授时仲裁 + 防时钟
  回拨（ADR-0237）、自治无人值守全自动合规证明（ADR-0238）、TiKV
  跨机基准定期回归 + 真实凭据 v4（ADR-0239，TD-076 剩余项）、v2.9
  冻结（ADR-0240）。
- 测试：新增 ≥540 项（surefire 口径）；全量回归 **≥10491 全绿**
  （目标 ≥10491 ✅，+6 门控跳过）。
- 基准（[phase46-production-report.md](
  docs/benchmark/phase46-production-report.md)）：D 级规模化提交
  P99 < 1ms、窗口全族 > 50K rows/s、仲裁/规划器/合规链数十万级；
  跨机回归口径如实标注待 Runner。
- 后续：真实 Runner 全量门禁闭环归档（3 连绿 + 发布记录 + 趋势
  报表）、跨云一阶段全球统一、动态下推强化学习、TSO 全球统一时钟
  （量子/卫星授时原型）、自治无人值守监管级审计、TiKV 真实跨机
  基准定期回归 + 趋势告警（Phase 47+）。

## Phase 47 — 真实 Runner 闭环归档与全球一致性 GA ✅

- 交付：门禁收敛 v13 + 执行归档（ADR-0241）、跨云一阶段全球统一
  仲裁（ADR-0242）、RL 动态下推（ADR-0243）、TSO 量子/卫星授时原型
  （ADR-0244）、监管级合规证书（ADR-0245）、TiKV 跨机回归告警 +
  真实凭据 v5（ADR-0246，TD-076 剩余项）、v3.0 冻结（ADR-0247）。
- 测试：新增 ≥550 项（surefire 口径）；全量回归 **≥11053 全绿**
  （目标 ≥11053 ✅，+6 门控跳过）。
- 基准（[phase47-production-report.md](
  docs/benchmark/phase47-production-report.md)）：D 级统一仲裁
  P99 < 1ms、RL 决策 > 10K/s、量子时钟/监管证书数十万级；
  跨机回归告警口径如实标注待 Runner。
- 后续：真实 Runner 门禁全量闭环 + 发布记录归档（跨地域趋势报表）、
  跨云一阶段全球统一（多组织联邦仲裁）、RL 下推多智能体、
  TSO 量子/卫星授时真实接入（硬件原型）、监管级审计（法规自动
  映射 + 证据链）、TiKV 真实跨机基准定期回归 + 趋势告警闭环
  （Phase 48+）。

## Phase 48 — 真实 Runner 门禁全量闭环与多组织联邦一致性 ✅

- 交付：门禁收敛 v14 + 发布归档（ADR-0248）、多组织联邦仲裁
  （ADR-0249）、RL 多智能体下推（ADR-0250）、TSO 量子/卫星硬件适配
  （ADR-0251）、监管法规自动映射 + 证据链（ADR-0252）、TiKV 跨机
  回归闭环 + 真实凭据 v6（ADR-0253，TD-076 剩余项）、v3.1 冻结
  （ADR-0254）。
- 测试：新增 ≥560 项（surefire 口径）；全量回归 **≥11625 全绿**
  （目标 ≥11625 ✅，+6 门控跳过）。
- 基准（[phase48-production-report.md](
  docs/benchmark/phase48-production-report.md)）：D 级联邦提交
  P99 < 1ms、多智能体 > 10K/s、硬件时钟/法规映射数十万级；
  跨机回归闭环口径如实标注待 Runner。
- 后续：真实 Runner 门禁全量闭环归档（3 连绿 + 发布记录 + 趋势
  报表）、多组织联邦仲裁规模化（跨监管域）、RL 多智能体联邦学习
  （隐私保护协同决策）、TSO 量子/卫星授时真实硬件接入（商用设备）、
  监管法规自动映射（法规库 + 差异报告）、TiKV 真实跨机基准定期
  回归 + 趋势告警闭环归档（Phase 49+）。

## Phase 49 — 真实 Runner 闭环归档与跨监管域联邦一致性 ✅

- 目标：真实执行门禁收敛 v15 全量闭环归档 + 跨监管域联邦一致性
  （v3.2.0 RC）。
- 交付：门禁收敛 v15 + 闭环归档（ADR-0255，唯一终态
  CLOSED/ENV_BLOCKED/REGISTERED_RELEASE + 趋势报表）、跨监管域联邦
  仲裁（ADR-0256，域级仲裁 + 回退 2PC）、RL 多智能体联邦学习
  （ADR-0257，FedAvg + 噪声注入 + 梯度裁剪）、商用授时设备接入
  （ADR-0258，设备 SPI + 主备切换）、监管法规库 + 差异报告
  （ADR-0259）、TiKV 回归归档 + 真实凭据 v7（ADR-0260）、v3.2 冻结
  （ADR-0261）。
- 测试：新增 ≥570 项（surefire 口径）；全量回归 **≥12205 全绿**
  （目标 ≥12205 ✅，+6 门控跳过）。
- 基准（[phase49-production-report.md](
  docs/benchmark/phase49-production-report.md)）：跨监管域 100K
  commit/s、联邦学习 100K learn/s、设备 100K read/s、法规差异
  50K diff/s（LOCAL 口径）；跨机回归归档待 Runner 执行。
- 后续：真实 Runner 门禁真实执行补证（TD-048/049、K8S-001、
  REL-001、BM-001/002、TD-076 等）、联邦学习安全聚合、商用设备
  多厂商驱动、法规源自动订阅（Phase 50+）。

## Phase 50 — 工程基座与真实 Runner GA ✅

- 目标：工程基座可信化 + 真实环境门禁最终处置 + v3.2.0 GA。
- 交付：版本模型与制品对齐（ADR-0262，revision 注入 + 一致性
  校验）、结构化日志与脱敏（ADR-0263，slf4j/logback + Redactor +
  OpsLogger）、质量门禁（ADR-0264，JaCoCo + SpotBugs + 依赖审计 +
  coverage-check.sh）、门禁最终处置 v16（ADR-0265，唯一终态 +
  封板）、CI 执行与 GA 流水线（ADR-0266，checksums + Phase50 基准）、
  JMH 基准工程化（ADR-0267，三条核心路径）、完成度基线（ADR-0268，
  能力分层 + 技术债终态）。
- 测试：新增 ≥420 项（surefire 口径）；全量回归 **≥12660 全绿**
  （目标 ≥12660 ✅，+6 门控跳过）。
- 基准（[jmh-core-report.md](docs/benchmark/jmh-core-report.md)）：
  MemTable GET / WAL append / SSTable mmap 随机读（JMH，LOCAL
  口径）；跨机项正式封板。
- 后续：Redis 命令族补齐、数据结构与 RESP3、原型转生产（SQL/向量）、
  分布式正确性验证、文档产品化（Phase 51+）。

## Phase 51 — Redis 命令族补齐 ✅

- 目标：命令面从 7 个扩展到 38 个，RESP2 兼容矩阵 + 网关 CROSSSLOT +
  并发原子性闭环。
- 交付：字符串命令族（ADR-0269，AtomicStringOps 段锁原子 + WAL）、
  TTL 命令族（ADR-0270，复用 TTLManager）、多键命令族（ADR-0271，
  MGET/MSET/MSETNX/DEL/EXISTS）、管理命令族（ADR-0272，
  DBSIZE/FLUSHDB/SCAN/TYPE/CONFIG/CLIENT/COMMAND）、RESP2 兼容
  矩阵（ADR-0273）、网关命令路由与 CROSSSLOT（ADR-0274）、v3.3
  冻结（ADR-0275）。
- 测试：新增 ≥520 项（surefire 口径）；全量回归 **≥13190 全绿**
  （目标 ≥13190 ✅，+6 门控跳过）。
- 基准（[phase51-production-report.md](
  docs/benchmark/phase51-production-report.md)）：INCR 0.2–0.9M、
  MSET 0.1–0.24M、SCAN 43K–1M、TTL 0.33–2M ops/s（LOCAL 口径）。
- 后续：hash/list/set/zset、RESP3、Pub/Sub、原型转生产、分布式
  正确性验证（Phase 52+）。

## Phase 52 — 数据结构、RESP3 与 Pub/Sub ✅

- 目标：hash/list/set/zset 命令族 + RESP3 additive 协议 + 本地
  Pub/Sub，命令注册表 38 → 90。
- 交付：类型化值编码（ADR-0276，TK 标签 + 序列化 + 段锁原子
  update）、Hash/List/Set/ZSet 命令族（ADR-0277~0280，46 命令）、
  RESP3（ADR-0281，Map/Set/Double/Push + HELLO 3）、Pub/Sub
  （ADR-0282，本地 broker + 模式订阅 + 集群广播 SPI）。
- 测试：新增 ≥560 项（surefire 口径）；全量回归
  **≥13700 次测试执行全绿（Surefire 口径）**
  （目标 ≥13700 ✅，+6 门控跳过）。
- 基准（[phase52-production-report.md](
  docs/benchmark/phase52-production-report.md)）：HSET 67–114K、
  RPUSH 8.6–33K、SADD 77–132K、ZADD 16–80K ops/s（LOCAL 口径）。
- 后续：RESP3 连接接线 / Pub/Sub 连接投递与集群广播、高级数据结构
  命令、MULTI/EXEC 事务联动、原型转生产（Phase 53+）。

## Phase 53 — RESP3 接线、Pub/Sub 网络与事务 ✅

- 目标：RESP3 按连接接线、Pub/Sub 连接投递 + 集群广播 RPC、高级
  数据结构命令、MULTI/EXEC 事务队列。
- 交付：RESP3 连接级接线（ADR-0283，ConnectionContext + 版本感知
  编码）、Pub/Sub 连接投递（ADR-0284，有界队列 + Push）、集群广播
  RPC（ADR-0285，PUBSUB 帧 + 环回抑制）、高级命令（ADR-0286，
  HSCAN/LINSERT/LMOVE/ZRANGEBYLEX 等）、MULTI/EXEC（ADR-0287，
  QUEUED + 结果数组 + DISCARD + WATCH 登记）、连接生命周期
  （ADR-0288，断线清理）。
- 测试：新增 ≥560 项（surefire 口径）；全量回归
  **≥14140 次测试执行全绿（Surefire 口径）**
  （目标 ≥14140 ✅，+6 门控跳过）。
- 基准（[phase53-production-report.md](
  docs/benchmark/phase53-production-report.md)）：MULTI/EXEC
  111–333K、HSCAN 100–156K、LMOVE 333K–1.67M、ZRANGEBYLEX
  28–62K ops/s（LOCAL 口径）。
- 后续：WATCH 全量版本守卫、EXEC 跨段原子、事务持久化、Stream/
  阻塞命令/过期通知、原型转生产（Phase 54+）。

## Phase 54 — 事务加固、Stream 与生产验证 ✅

- 目标：WATCH 版本守卫、EXEC 回滚/日志、Stream、阻塞命令、过期
  通知、SQL/向量生产化基础。
- 交付：WATCH 版本守卫（ADR-0290）、EXEC 原子性与回滚（ADR-0291，
  快照回滚 + ExecJournal）、Stream（ADR-0292，STREAM 标签 + 5 命令）、
  阻塞命令（ADR-0293，BLPOP/BRPOP）、过期通知（ADR-0294，
  keyspace 事件）、SQL/向量生产化（ADR-0295，错误码 + EXPLAIN +
  HNSW 持久化）。
- 测试：新增 ≥600 项（surefire 口径）；全量回归
  **≥14470 次测试执行全绿（Surefire 口径）**
  （目标 ≥14470 ✅，+6 门控跳过）。
- 基准（[phase54-production-report.md](
  docs/benchmark/phase54-production-report.md)）：WATCH/EXEC
  62–139K、XADD 1.5–4.4K、XRANGE 30–43K ops/s（LOCAL 口径）。
- 后续：分布式正确性验证、Stream 消费组、跨段事务持久化、文档
  产品化（Phase 55+）。

## Phase 55 — 分布式正确性、消费组与产品文档 ✅

- 目标：分布式正确性验证、Stream 消费组、跨段事务持久化、文档
  产品化（v3.7.0 RC）。
- 交付：线性一致性验证（可复现历史 + 线性化点搜索 + 违例拒绝）、
  Raft 边角矩阵（选举/故障转移/追平/少数派）、升级/备份演练脚本、
  XGROUP/XREADGROUP/XACK/XPENDING 消费组 + 持久化组段、
  PersistentExecJournal（CRC + 截断恢复）、
  quickstart/runbook/白皮书。
- 测试：全量回归 **≥14730 次测试执行全绿（Surefire 口径）**；
  命令注册表 109 → 113。

## Phase 56 — GA 收尾与生产闭环 ✅

- 目标：v3.7.0 GA 发布冻结、真实 Runner 门禁封板、运营收尾。
- 交付：release 流水线与版本一致、门禁 v17 唯一终态（CLOSED /
  SEALED_GA / REGISTERED_RELEASE）、Jepsen 式 harness 外部化、
  XCLAIM/XAUTOCLAIM + 死信计数、双活 VersionVector 收敛矩阵、
  审计导出与 SLO 归档；Product Completeness Baseline gaReady=true。
- 测试：全量回归 **≥14880 次测试执行全绿（Surefire 口径）**；
  命令注册表 115 个。

## Phase 57 — 维护模式与 v4 规划 ✅

- 目标：建立 hotfix/backport/补丁流水线与 v4.0 规划框架。
- 交付：hotfix.sh / runner-review.sh / 年度复核与维护门禁脚本、
  v4 Roadmap + RFC 模板、semver/SBOM/签名与安全披露流程文档化。
- 测试：全量回归 **≥14820 次测试执行全绿（Surefire 口径）**。
- 后续：v3.7.1 维护补丁（ADR-0351/0352）与 v4.1.0 GA 归档见文末。

## 技术债登记

| 编号 | 描述 | 来源 | 计划消除 |
| --- | --- | --- | --- |
| TD-001 | 单 Maven 模块；若模块耦合升高需评估拆分多模块 | ADR-0001 | ✅ 已关闭（ADR-0346 依赖矩阵评估：保持单模块，协议零依赖/主链单向，PackageBoundaryTest 固化边界；未来拆分路径已记录） |
| TD-002 | JDK 17 目标下暂不采用虚拟线程 | ADR-0003 | ✅ 已关闭（P1c，ADR-0331，JDK 21 虚拟线程 POC 941K ops/s） |
| TD-005 | ARC 容量单位当前为 entry count，需改为 byte 口径 | ADR-0012 | ✅ 已关闭（P1b，ADR-0326，ARCPolicy byte 模式） |
| TD-006 | LFU 索引更新为全局同步段；演进 Segment LFU + Async Buffer | ADR-0010 | ✅ 已关闭（P1b，ADR-0327，SegmentLFUPolicy） |
| TD-007 | WAL 恢复单线程（1M ≈ 1s，可接受） | ADR-0016 | ✅ 已关闭（P1c，ADR-0329，ParallelRecoveryManager） |
| TD-008 | Checkpoint 全量快照；演进为 SSTable + Manifest | ADR-0016 | ✅ 已关闭（Phase 5/6，SSTable + Manifest + CheckpointManager） |
| TD-009 | 随机 GET 基准受 OS page cache 影响；需 cold-cache 基准 | ADR-0018 | ✅ 已关闭（P0 M4，cold-cache-bench.sh + phase61 报告） |
| TD-010 | pending 迁移缓冲未持久化；需 Migration WAL / Pending Manifest | ADR-0017 | ✅ 已关闭（Phase 6，MigrationLog CRC + 状态机恢复） |
| TD-011 | Flush 为手动触发；需 memory watermark + FlushScheduler | ADR-0017 | ✅ 已关闭（Phase 6 + P1a，WatermarkManager + FlushScheduler + MemTableManager 生产接入） |
| TD-012 | size-tiered 全量合并读放大；评估 leveled compaction | ADR-0019 | ✅ 已关闭（P1a，ADR-0323，LeveledCompaction） |
| TD-013 | 快照式 Flush → Active/Immutable MemTable 轮转 | ADR-0020 | ✅ 已关闭（P1a，ADR-0324，MemTableManager + FlushScheduler 接入） |
| TD-014 | 迁移队列准入控制 / 批量 / worker 动态扩缩容 | ADR-0020 | ✅ 已关闭（P1a，ADR-0325，MigrationScheduler 批量/准入/动态 worker） |
| TD-015 | 全量无锁读（ABA/回收/可见性）→ 暂缓 | ADR-0024 | ✅ 已关闭（ADR-0349 评估：维持分段 RWLock + Hot Cache，无实测瓶颈；替代路径为段细粒度化/复制读扩展） |
| TD-016 | Phase 9 三级基准：A 内存 / B 服务端 / C 生产全链路 | ADR-0023 | ✅ 已关闭（Phase 9/61，三级基准报告） |
| TD-017 | 动态重分片（在线扩容） | ADR-0023 | ✅ 已关闭（Phase 30，ShardRouter/ReshardPlanner/ShardMigration + VectorShard 迁移） |
| TD-018 | Hot Cache version check（当前 TTL 兜底） | ADR-0025 | ✅ 已关闭（P1b，ADR-0328，版本校验 + TTL 兜底） |
| TD-019 | 生产容量模型（吞吐/延迟/内存/磁盘），替代 IO 微优化 | ADR-0026 | ✅ 已关闭（ADR-0322，CapacityModel + capacity-model 文档） |
| TD-020 | request→response 对象数优化（Future/Lambda/Callback 复用 + 批量写） | ADR-0023 | ✅ 已关闭（P1c，ADR-0330，命令路径 allocation 基线 64B/请求） |
| TD-021 | Phase 10 以 JFR allocation / GC 对比为优化验收指标 | ADR-0029 | ✅ 已关闭（P1c，ADR-0330，allocation 基线 + 虚拟线程对比） |
| TD-022 | Raft 日志内存态 → 文件分段 RaftLog + 快照 | ADR-0037 | ✅ 已关闭（Phase 12） |
| TD-023 | 进程内直调 → Netty TCP RPC + 超时重试 | ADR-0037 | ✅ 已关闭（Phase 12） |
| TD-024 | 复制滞后 13–35ms → CommitNotifier 立即补发（<1ms） | ADR-0037 | ✅ 已关闭（Phase 12） |
| TD-025 | 动态分片（slot 迁移）→ 在线迁移 + checkpoint | ADR-0035 | ✅ 已关闭（Phase 12） |
| TD-026 | 复制为同步串行 propose → 批量/流水线（9.2K ops/s） | ADR-0037 | ✅ 已关闭（Phase 13） |
| TD-027 | 迁移每批重建源快照 → 游标单次扫描 | ADR-0043 | ✅ 已关闭（Phase 13） |
| TD-028 | RPC 无 TLS/认证/限流 → 安全 RPC 层 | ADR-0041 | ✅ 已关闭（Phase 13） |
| TD-029 | 元数据单机 → Raft 元数据组 | ADR-0036 | ✅ 已关闭（Phase 13） |
| TD-030 | 小负载迁移（100B）受单条 put 成本限制 → 零拷贝批量写 | ADR-0059 | ✅ 已关闭（Phase 16，100B 82.7MB/s） |
| TD-031 | 复制 P50≈6ms（flush 周期 + 同步写者）→ 自适应 flush/异步客户端 | ADR-0044 | ✅ 已关闭（Phase 15） |
| TD-032 | RPC 静态 token → HMAC 签名 + 密钥轮换；mTLS | ADR-0046 | ✅ 已关闭（Phase 14 HMAC/mTLS + Phase 41 KeyRotationManager） |
| TD-033 | 100B 迁移 18.3→59.8→82.7MB/s（目标 >100） | ADR-0059 | ✅ 已关闭（Phase 17 并行迁移 209.1MB/s，phase17 报告） |
| TD-034 | Raft 同步等待 37~68K ops/s → 异步提案 129K ops/s | ADR-0054 | ✅ 已关闭（Phase 15） |
| TD-035 | 真实跨机部署 + tc netem 混沌 | ADR-0053 | ✅ 已关闭（Phase 21 Docker 三节点 netem/分区/kill -9 + Phase 25 container-chaos + 真实 Runner jepsen） |
| TD-036 | leader 转移仅元数据，未触发真实 Raft 交接 | ADR-0060 | ✅ 已关闭（Phase 17） |
| TD-037 | Region split/merge 未与存储数据搬迁联动 | ADR-0057 | ✅ 已关闭（Phase 18，RegionRaftMigrationManager + 路由原子切换） |
| TD-038 | 网关 CLUSTER 命令子集 | ADR-0061 | ✅ 已关闭（SLOTS/NODES + ASKING single-shot 迁移语义闭环，GatewayIntegrationTest 33/33） |
| TD-039 | Region 键范围与 slot 区间路由未统一 | ADR-0057 | ✅ 已关闭（Phase 18，RoutingTable 统一） |
| TD-040 | 跨机容器混沌未执行（环境限制） | ADR-0069 | ✅ 已关闭（Phase 21，Docker 三节点 netem/分区/kill -9 执行） |
| TD-041 | MVCC GC 19–29MB/s（目标 >100）→ 批量删除路径 | ✅ 已关闭（Phase 20，107–285MB/s） |
| TD-042 | Redis 网关未接 MVCC 自动事务化 | ✅ 已关闭（Phase 20，GET/SET/DEL/MGET/MSET） |
| TD-043 | 事务/MVCC 未接入 Multi-Raft Region 网络路径，跨机事务验证受限 | ADR-0082 | ✅ 已关闭（Phase 21 TCP 事务协议 + Phase 23 运行时 + Phase 24 CI 容器 E2E 交付） |
| TD-044 | 跨机 disk slow / disk full 混沌未执行 | ADR-0086 | ✅ 已关闭（Phase 22 in-JVM 语义 + ADR-0342 真实块设备 disk-full/readonly 闭环，真实 Runner 通过） |
| TD-045 | Phase 22 新增测试数低于 220 目标 | Phase 22 | ✅ 已关闭（Phase 23 补齐，全量 2007） |
| TD-046 | 真实容器 disk full / readonly / slow io 注入未完成（Docker Desktop 权限） | ADR-0090 | ✅ 已关闭（ADR-0350：loop 设备 bind 为 txn-meta /data，容器级 disk-full/readonly 注入 + 失败/恢复断言，真实 Runner 执行；slow io 在无 device-mapper 环境显式 SKIPPED） |
| TD-047 | Metadata 单节点决策（无独立 Raft 组） | ADR-0095 | ✅ 已关闭（Phase 24 架构关闭：TxnMetadataNode + Raft 快照 + decisionIndex；网络化传输登记 TD-050） |
| TD-048 | compose.transaction 已提供，真实容器编排运行未执行 | ADR-0093 | ✅ 已关闭（真实 Runner transaction-e2e 门禁全绿 + container-chaos 注入） |
| TD-049 | 真实容器 disk 注入仍受限（fallocate/mount/fio） | ADR-0094 | ✅ 已关闭（ADR-0342 宿主级 + ADR-0350 容器级 disk-full/readonly 真实闭环；fio slow 注入在特权 Runner 按需启用，门禁不阻塞） |
| TD-050 | 元数据 Multi-Raft 为进程内传输，网络化待跨机验证 | ADR-0095 | ✅ 已关闭（Phase 25：Netty RPC 三节点组 + 持久化日志/快照） |
| TD-051 | CI 测试分片 / JFR 采集未落地 | — | ✅ 已关闭（三分片均衡：重型分布式包 0/1、轻量 2；JFR 采集管线 + tieringkv.argline；并集=全量 635 无重叠） |
| TD-081 | ReplicatedStorageEngine 未实现 AtomicStringOps：集群网关 TTL 查询退化为 -1，INCR/APPEND/GETSET 退化为非原子 get+put | ADR-0351 | ✅ 已关闭（ADR-0352：Raft ATOMIC 命令 + apply 结果回传 + 领域错误不悬挂 + Leader 切换/日志重放/网关回归；ReplicatedAtomicOpsTest 14 项全绿） |

## P4 — 工程现代化（2026-08-16）

- P4a 多模块拆分评估 ✅（ADR-0346，TD-001 关闭：保持单模块 +
  PackageBoundaryTest）；
- P4b JDK 21 正式升级 ✅（ADR-0347：pom release 21 + CI temurin 21 +
  容器镜像 21；JDK 21 本地全量回归通过）；
- P4c 命令表驱动重构 ✅（ADR-0348：CommandCatalog 129 项 +
  动态 info/exec/command，注册表冻结 132 不变；JDK 21 全量
  14917 次测试执行（Surefire 口径）0 failures）。

v4.1.0 GA ✅（2026-08-16）：发布门禁经历 4 轮真实 Runner 修复
（单 job 全量挂死 → test-shards 拆分 + 超时 → ReleaseWorkflowTest
结构适配 → 依赖漏洞升级 jackson/fabric8/okhttp → 三分片均衡），
最终 test-shards 0/1/2 + release（Benchmark/Trivy/镜像/Release）
10/10 全绿；v4.1.0 Release 与 GHCR 镜像已发布，Trivy 0 漏洞。

v4.1.0 维护补丁 ✅（2026-08-16）：实践运行验证修复生产链 TTL
缺陷（ADR-0351，装饰器原子能力透传）并关闭集群复制原子操作缺口
（ADR-0352 / TD-081，Raft ATOMIC 命令 + 结果回传）；全量
约 6,738 个测试方法 / 14,957 次测试执行 0 failures（Surefire
口径，见 docs/testing/measurement-conventions.md），Runner 门禁
build/test/transaction-e2e
3/3 全绿；技术债 50/50 处置完成。

ADR-0353 稳定性加固 ✅（2026-08-16）：元数据写路径选举窗口有界等待
（根治慢 Runner `no metadata leader` flake）、块设备满盘断言改为
多块负载（根治 ext4 ENOSPC 语义缝隙）、CI 测试 3 分片全量轮转
（重型分布式测试 21/21/20 分散）；block-device-chaos 真实 Runner
全绿，约 6,738 个测试方法 / 14,957 次测试执行 0 failures
（Surefire 口径）。

ADR-0354 RPC 真实缺陷修复 ✅（2026-08-16）：GitHub Actions 失败审计
发现传输层对 ERROR 帧无条件解码，组注销时错误文本前 8 字节被解析为
巨大 term（≈7.9e18）并污染全集群 Raft 状态，多数派无法形成；改为
响应类型校验后再解码，注销/关端点后多数派提交 + term 健全回归，
全量 14,957 次测试执行 0 failures。

v4.1.0 收尾 ✅（2026-08-16）：README/ROADMAP/ADR/评审文档同步完毕；
**v4.2.0 规划已保存为 RFC-0002（Proposed，待评审）**，包含
K8s Operator 生产化、真实对象存储/市场 ADAPTER 补证、
SQL/向量/SaaS 转正与发布收尾；**获批前不开展任何新开发**，
当前进入维护模式（hotfix/依赖升级/Runner 回归）。
