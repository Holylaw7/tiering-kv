# Changelog

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [Unreleased]

## [7.4.0] - 2027-01-02

### Added（Innovation B · AI Agent Memory 统一冷热记忆层、升级恢复门禁与发布闭环）

- **可选单进程 AI Agent Memory 适配层（`tiering-agent-memory-7.4.0-shaded.jar`，PR #7 / PR #9 / PR #10）**：
  - `tiering-server` 新增启动期 `ServerExtension` SPI（默认 `agent-memory.enabled=false` 零额外线程/端口/索引与零 RESP 热路径开销；基础 `ghcr.io/holylaw7/tiering-kv` 镜像与 `tiering-server` shaded JAR 保持纯净，不打包扩展模块；显式开启却缺失 SPI 实现时 Fail-Loud 拒绝启动）；
  - 交付 K1 单 KV 二进制编码（`am:v1:rec:<nsHash>:<id>`，CRC32C + 尾置 `float32` 向量 + 前向兼容 `HAS_EXT_TLV`）、Working Memory `touch_ttl_ms` 原子只延不缩滑动 TTL、分桶 Episodic `ValueType.STREAM`、回环-only HTTP/JSON 数据面（先鉴权后读体、Bearer Token 租户/Agent 隔离、非回环/无口令 RESP Fail-Closed 门禁、统一 `<= 32 KiB` 响应硬顶）及纯标准库 Python 适配层（`integrations/python/tiering_agent_memory/`）；
  - 交付分段 HNSW/SQ8（`hnsw_sq8_rerank` / `hnsw_sq8` / `hnsw` / 默认 `exact`，复用 `tiering-storage` 4 路 `Math.fma` 距离核与 SQ8 量化，小段/过滤/混合权重/`> 30%` 墓碑自动回退精确评分并回检权威 K1）、7 分类全局与按租户硬预算账本（`IndexBudgetManager` + `IndexLease` 钉住保护 + `COLD_EVICTED` 冷段驱逐 + `include_cold=false` 跳过提示）、确定性幂等 `POST /v1/memory/consolidate`、无状态 MCP Streamable HTTP（`POST /mcp`，`2025-03-26` + `2025-06-18` 协商，8 工具）及回环-only `McpStdioBridge`，并冻结 `v7.4.1` E1–E5 契约（[mvp2-and-v741-contracts.md](docs/agent-memory/mvp2-and-v741-contracts.md)）。
- **真实 R1 / R2 双臂基准验收（[v7.4.0-agent-memory-r1-r2-report.md](docs/benchmark/v7.4.0-agent-memory-r1-r2-report.md)，PR #12）**：
  - R1 紧凑档（`100k × 384d`，`-Xmx512m` vs RAM `-Xmx4g`）**11/11 门禁全过**：`VmRSS peak -20.0% / steady -13.0%`、`index_resident -70.0%`、`recall@10 = 0.9996`（纯 ANN `0.9992` / 过滤回退 `1.0000`）；
  - R2 全量 100 万条（`1,000,000 × 384d`，`Swap = 0 MiB`，零外推）**11/11 门禁全过**：`VmRSS peak 5,317.79 → 2,466.63 MiB (-53.6%)`、`steady 5,141.97 → 2,329.04 MiB (-54.7%)`、`index_resident 2,618.61 → 785.58 MiB (-70.0%)`、Hot Working GET `5,885.84 → 6,372.73 QPS (+8.3%，P99 -8.0%)`、`recall@10 = 1.0000`，优雅与 `kill -9` 重启及 Phase 6（`consolidate` + `/mcp` + `McpStdioBridge` + 实网 `include_cold=false`）全部通过。
- **真实 `v7.3.5 → v7.4.0` 升级/回滚/PITR 恢复门禁与发布闭环（PR #12）**：
  - 新增 `scripts/upgrade-recovery-gate.sh`（G0–G6，Lane A Off + Lane B On）替换占位脚本 `scripts/upgrade-drill.sh` 与 `scripts/restore-drill.sh`，配套 `ReleaseAndUpgradeGateTest`；
  - 升级 `scripts/version-check.sh`（结构化精确防假通过 + `--expect-tag` / `GITHUB_REF_NAME == v<revision>` 强一致校验）、`scripts/module-sync-check.sh`（R1–R4）与 `.github/workflows/release.yml`（生成 `checksums.sha256` 前完整打包全部运行时 JAR 并随 Release 交付 `tiering-agent-memory-7.4.0-shaded.jar`）。

### Fixed & Hardened

- **安全不变量门禁、基础可靠性与依赖清零（PR #8 / PR #9 / PR #11 / PR #12）**：落地控制面安全不变量测试套件、`AuditService.record` 默认 Fail-Closed 与 `block-device-chaos` 真实 EROFS 校验；加固 TTL 过期堆、WAL `/readyz`、逻辑备份与 `DefaultMemoryStore` 并发边界；修复 `JsonApiCodec.buildNotice()` 在非降级/非截断路径遗漏 `include_cold=false` 提示的 HTTP 契约缺陷并补回归测试；升级 `console-web/package-lock.json` `js-yaml` `4.3.2 → 4.3.3` 修复 `GHSA-2xrw-5p2q-h55j`（`npm audit --audit-level=high` 零漏洞）。

### Verification

- 全仓 7 个 Java 模块累计 **16,052 项非基准单测（0 失败 / 0 错误）+ 5 项 Python 适配层契约单测 + 95 项前端 Vitest（行覆盖 `88.77%`）** 全绿、**7/7 JaCoCo 达标（合计 LINE `87.81%` / BRANCH `72.95%`）** 与 **7/7 `SpotBugs High = 0`**、`npm audit --audit-level=high` 0 高危、`OpenApiSnapshotTest`/`gen:api` 0 漂移、`scripts/version-check.sh` 18 文件与 tag 强一致校验及 `scripts/module-sync-check.sh` R1–R4 全绿、真实 `v7.3.5 → v7.4.0` 双通道升级/回滚/物理恢复门禁 G0–G6 全绿、真实 R1（11/11）与全量 1M R2（11/11）基准验收通过、`.trivyignore = 0`；**`tiering-cluster` 核心协议代码零改动，维持 `Experimental`**，100% 向前兼容 `v7.3.5`。

## [7.3.5] - 2026-12-27

### Fixed & Hardened（`v7.3.4` 运维可观测安全与边界加固热修复）

- **动态日志级别并发与停机竞态收口**：`DynamicLogLevelService` 以统一锁串行化状态迁移、`scheduler.schedule`、`Logger.setLevel` 与 `shutdown()`，新增递增 `generation` 校验与 `closed` 标志，严格先 `schedule` 成功再 `setLevel`（失败回滚），杜绝 `DEBUG`/`TRACE` 永久残留。
- **诊断包 SlowLog 默认拒绝全脱敏**：`DiagBundleService` 对 `instance/slowlog.json` 统一将所有原始 `args` 遮盖为 `<redacted>` 并脱敏 `message`，防止业务命令参数凭据随诊断包外泄。
- **未认证日志放大与高频 4xx 限频**：`HelloCommand` 与 `AuthCommand` 共享 1s CAS 限频器 `AuthFailureLogLimiter` 与 `suppressed` 汇总；控制台新增 `LogRateLimiter` 对 `AuthService` IP/账号限流命中与 `GlobalExceptionHandler` 4xx/401/403 重复 WARN 限频并在抑制期降级为 `DEBUG`。
- **结构化 JSONL 脱敏与格式完整性**：升级 `SensitiveValueRedactor` 与 `ConsoleJsonLinesEncoder`（支持 `ctx` key-aware 脱敏、JSON/带引号凭据及大小写不敏感路径令牌 URL 脱敏）；移除 `OpsLogQueryService.collectRecentWarnErrorLines` 对已序列化整行 JSON 跑扁平正则的做法，改为 `JsonNode` 字段级脱敏并重序列化自检，确保逐行合法可解析。
- **诊断包真实截断标记与完整边界裁剪**：`collectRecentWarnError` 与 `scrapePrometheusSafe` 回传真实 `truncated` 状态与原因汇入 `manifest.json`（含 `truncatedReasons`/`entryTruncated`/`logScannedLines`）；JSON/JSONL/文本条目均按完整记录/行与 UTF-8 边界裁剪，64 KiB 预算下所有 `.json`/`.jsonl` 100% 合法可解析。
- **强一致导出审计与非法路径保护**：`DiagBundleService` 外层 `try/catch/finally` 覆盖 `RuntimeException` 路径审计，通过 `AuditService.recordStrict` 杜绝审计落盘失败静默放行；`OpsLogQueryService` 捕获 `InvalidPathException`/`DirectoryIteratorException` 安全跳过非法路径，配置摘要改为 null-safe Map。
- **日志分页防溢出、扫描字节硬顶与 WAL 热路径零查找**：`OpsLogQueryService` 分页改 `long` 防 `int` 溢出，新增 `console.ops.query-max-scan-bytes`（默认及硬顶 `16 MiB`）、空行计入扫描配额并用 `Math.min` 夹紧上限；`WALWriter` 慢 fsync 阈值改为类初始化缓存 `volatile long`，热路径仅单次 primitive `long` 比较、零 `System.getProperty` 查找；`RequestCorrelationFilter` 全量 `MDC.put` 包入 `try/finally`，双侧 JSONL 编码器兜底行改为纯常量字符串。

### Verification

- 全仓 6 模块累计 **15,955 项 Java 单测（净增 16 例 Red → Green 回归）+ 95 项前端 Vitest** 全绿、`6/6` JaCoCo（`88.09%`）与 `SpotBugs High = 0`、`OpenApiSnapshotTest` 0 漂移、`./scripts/version-check.sh` 18 文件一致、`.trivyignore = 0`；**`tiering-cluster` 核心协议代码零改动，维持 `Experimental`**，100% 向前兼容 `v7.3.4` / `v7.3.3`。

## [7.3.4] - 2026-12-27

### Added & Observability（Phase 1：轻量运维日志骨架与 `X-Request-Id` 前后端全链路关联）

- **统一 JSONL 日志契约、脱敏防注入与防爆盘滚动（零三方 JSON/ELK 依赖）**：
  - `tiering-protocol` 新增 `JsonLinesEncoder`、`LogSanitizer`、`OpsEventCode` 与 `OpsStructuredLog`（SLF4J 2.0 `KeyValuePair`，级别未启用零分配），`console-server` 新增 `ConsoleJsonLinesEncoder`、`OpsEventCode`、`OpsStructuredLog` 并扩展 `SensitiveValueRedactor`；统一遮罩凭据、`Authorization` 头、`tkv_*` API Key 明文与 URL 敏感段，折叠 `\r`/`\n` 与控制字符防日志注入、按 UTF-8 512 B 安全截断并完整 JSON 转义，编码器异常安全降级绝不递归打日志，严格保持 `level` 在 `msg` 之前以兼容既有日志正则门禁；
  - 数据面 `logback.xml` 与控制面 `logback-spring.xml` 启用 `SizeAndTimeBasedRollingPolicy`（默认单文件 `50 MiB` / `7` 天 / 总上限 `1 GiB` / `.jsonl.gz` / `cleanHistoryOnStart=true`）；`console-server` Dockerfile 与 Helm Deployment 补齐 `/app/logs` `emptyDir` 挂载适配只读根文件系统。
- **`X-Request-Id` 全链路关联与 `OpsEventCode` 4 大类事件接线**：
  - `console-web` 统一 HTTP 拦截器生成/透传 16 位十六进制 `X-Request-Id`，失败 Toast 支持一键复制与直达 `#/ops-logs?requestId=...`，`AuditView.vue` 新增按 `requestId` 一键跳转「查日志」；
  - `console-server` 加固 `RequestCorrelationFilter`（严格字符集/长度校验、`requestId`/`actor`/`clientIp` MDC 绑定、`finally { MDC.clear(); }` 与响应头回写），直接复用 `V12` `op_log.request_id`（无新 DDL）；`RespGateway` 单点收口全部 KV 运维命令结构化桥接日志（例行 `INFO`/批量 `SCAN` 默认降 `DEBUG`）；
  - 接入 `STORAGE_*`、`NET_BUDGET_*` / `NET_SLOW_CMD`、`AUTH_*`、`LIFECYCLE_*` 4 大类故障/慢路径/状态跃迁事件（WAL 慢 fsync 与慢命令均 1s CAS 限频；常规 `SET/GET` 成功热路径零 `INFO` 日志、零临时对象分配）。
- **运维日志检索、脱敏诊断包、TTL 动态调级与「运维日志」页签**：
  - 新增 `GET /api/v1/ops/logs`（仅 `ADMIN`/`OPS`，`OpsLogQueryService` 强制 `toRealPath()` 目录边界与防符号链接逃逸，上限 20,000 行 / 1 MiB）、`POST /api/v1/ops/diag-bundle`（仅 `ADMIN`/`OPS`，纯 JDK 脱敏 `.zip` 硬顶 10 MiB + `manifest.json` 截断标记 + `DIAG_BUNDLE_EXPORT` 审计留痕）与 `GET/PUT/DELETE /api/v1/ops/log-level`（仅 `ADMIN`、加入 `ApiKeyScope` 硬禁路径、`io.tieringkv.*` 白名单、默认 15 min / 上限 60 min `daemon=true` 自动回落线程 + `@PreDestroy` + `LOG_LEVEL_CHANGE` 审计）；无鉴权 `:9100` 端口保持只读指标，不暴露日志读写面；
  - `console-web` 新增 `OpsLogsView.vue`（`opsOnly: true` 守卫）并同步更新 `docs/api/openapi.json` 与 `schema.d.ts`。
- **JDK 内置 JVM 双账本透明化与 75% 容器内存预算预设**：
  - 新增 `JvmDualLedgerSnapshot`（`MemoryMXBean` + `BufferPoolMXBean` + `GarbageCollectorMXBean` + `VmRSS`），通过数据面 `/metrics`、`INFO MEMORY` 与控制面 `ConsoleMetricsBinder` 统一导出堆内/堆外/GC/RSS 双账本；
  - 更新 `deploy/resolve-jvm-opts.sh` 严格保障 `-Xmx + BlockCache + -XX:MaxDirectMemorySize <= 75%` 容器预算并输出 `-XX:MaxDirectMemorySize`，`<= 4 GiB` 默认 G1GC、`>= 8 GiB` 及 `performance` 默认 Java 25 分代 ZGC。

### Verification

- 全仓 6 模块累计 **15,939 项 Java 单测 + 95 项前端 Vitest** 全绿、`6/6` JaCoCo 与 `SpotBugs High = 0`、`OpenApiSnapshotTest` 0 漂移、`.trivyignore = 0`、远端 GitHub Actions **26/26 全绿**；同宿主机 A/B 对照验证 `v7.3.4` 零热路径退化；**`tiering-cluster` 核心协议代码零改动，维持 `Experimental`**，100% 向前兼容 `v7.3.3` 存量磁盘与协议格式。

## [7.3.3] - 2026-12-25

### Security & Reliability（全仓非集群安全与可靠性专项清零）

- **全仓 86 项非集群审计漏洞分三波（Wave 1–3）彻底清零**（覆盖 `tiering-protocol`、`tiering-storage`、`tiering-server`、`console-server` / `console-web` 与 `tiering-operator` / Helm / K8s / 脚本，零新增重型第三方依赖，100% 保持既有磁盘格式与协议向后兼容）：
  - **收口面 1 · 单连接全链路字节预算与背压**：将 `RespDecoder`（增量可恢复 `ArrayFrame` 状态机，消除半包 `O(N²)` 与嵌套数组内存放大）、`ResponseSequencer`（ring + overflow 字节记账与幂等释放）、`ResponseBatcher`、`MULTI` 队列（`1,024` 条 / `8 MiB` 硬顶）、`ScanCursorTable`（`1,024` 条 / `1 MiB` FIFO 有界）与 `PubSubBroker`（单连接/全局订阅硬顶、`O(own)` 反向退订索引、零克隆广播）纳入统一连接级配额；多值读命令编码前按 `long` 累加预算超限 Fail-Fast；`CommandHandler` 全出口经由 `maybePauseAutoRead` 与慢连接清理，协议错误置 `closing` 截断同批后续流水线帧，并为单条合法大响应（`8–16 MiB`）提供宽限同时保留持续积压 hard-limit 与软限计时。
  - **收口面 2 · 命令元数据单一事实源与边界收口**：新增 `CommandMetadata` 与 `CommandMetadataRegistry`（覆盖全量 173 条注册命令 + 4 条 ACL 保留命令），统一驱动 `AclPolicy`、`WriteCommands`、`CommandCommand`、Barrier 与路由键提取（取消默认 `args[0]` 兜底并补齐 `SLOWLOG`/`INFO`/`BGSAVE`/`PITR.*` 至 `@dangerous`，`TS.MRANGE`/`VECTOR.LIST` 按 ACL 过滤）；落地 64 条带 128B 缓存行填充 `PaddedStampedLock` `TxnBarrier` + `watchTokenOf()` 防 ABA、`EXEC` 全键快照回滚、`MULTI/EXEC` 内阻塞命令立即返 `nil`；补齐无溢出 `TTL` 算术、`INCRBYFLOAT` 指数/精度护栏、`JSONPath` 迭代深度与递归步数硬顶、复合结构统一 `CodecBounds`、`LMOVE` 异常回补源列表、`ZREMRANGEBYLEX +/+` 边界修正、`Stream`/`JSON` 畸形输入可控报错不断连、RESP3 特殊浮点 `,nan`/`,inf`/`,-inf` 规范输出与 `CONFIG SET requirepass` 拒绝纯空白口令。
  - **收口面 3 · 存储与停机一致性不变量**：WAL 段轮转先 `forceMetadata` + 新段打开 + 父目录 `fsync` 再切换关闭旧段，未确认写失败截断回滚并重同步 `stageBase`，`EVERY_SEC` 仅真实落盘/探活成功后清除异常锁存；`SSTableWriter` 32-bit 索引/Footer 溢出 Fail-Closed；`ColdStorageEngine` 先写 Manifest 再原子切换内存并延迟释放旧 reader，`Manifest` 零墓碑保持 v2 二进制兼容、含墓碑升 v3 持久化 `tombstoneCount`（读兼容 v1/v2）；单分片 `CheckpointManager` 默认落 CRC32C v2（读兼容 v1）；多分片 `WALManager.append(CLEAR_ALL)` Fail-Fast、`WALShard` 重启继承 `localSequence`；修复 `BlockCache` `< 4096 B` 分片硬顶抬高、`NativeGhostSet` FIFO 压缩及 OOME 双释放原子性；修复 `ColdFadviseExecutor` 原子队列配额与表前缀游标推进；`CgroupMemoryAutopilot` 限额丢失防抖、动态恢复激活与按容器内存比例精准卸压；`ShutdownManager` 静默门同时排空 `activeRequests + deferredRequests` 且不强行 `interrupt()` 在途写盘线程。
  - **收口面 4 · 控制台纵深安全与前后端联动**：统一规范化 URI 路径解码并 Fail-Closed 拦截异常编码绕过；统一 `redactUrl()` 脱敏并联动 `AlertsView.vue` 编辑态防脱敏串回写覆盖；`ProductionConfigGuard` 补齐占位符与存量库弱口令拦截；`OidcConfigValidator` 收紧 `redirect-uri` HTTPS 校验；登录限流升级原子 `tryAcquireAttempt` + `username+IP` 组合桶防定向锁号，并补齐等时 dummy BCrypt 与统一 401 文案；OIDC 入口增加每 IP 60 req/min 限流并将 IdP HTTP 交互移出 DB 事务；最后管理员保护加悲观行锁；修复已吊销 API Key 的活跃 SSE 断流与 `tokenVersion=0` 哨兵误踢；审计 CSV 导出中和公式前缀；PITR 窗口/台账对 `VIEWER`/`backup:read` 脱敏并对 `PITR.PLAN` 响应字段实施白名单校验；修改实例 host/port 未重输口令自动清空旧密；Nginx 透传 `X-Forwarded-Proto` 并补齐 HSTS；在线终端拦截 `BLPOP`/`BRPOP`；告警 Webhook 去重占位下沉至 worker 内并改用 `AbortPolicy`；`OutboundUrlGuard`/`K8sEndpointGuard` 补齐 Azure WireServer 地址封堵。
  - **收口面 5 · Operator / Helm / K8s / 脚本安全基线**：Operator 新增统一写前 `OperatorWriteGuard` fencing 与 `ownerReference UID` 校验、单射 DNS-1123 `childName`/标签、`isCronJobInSync` 全 spec-hash 比对、单射 `backupJobName` + 注解复核、CRD 可选 AUTH/TLS 与 NetworkPolicy 接线；Docker Compose 基础端口默认绑定 `127.0.0.1`、Helm 与 raw K8s 8 处工作负载模板补齐 `automountServiceAccountToken: false`、Helm NetworkPolicy 补齐 `metadata`/`storage` 内部 RPC 策略；raw K8s 清单去 `change-me` 占位并接入 `Secret`；清除 7+ 门禁/演练脚本静默假绿，`cloud-gate.sh` 移除世界可写临时目录 JAR 候选并加严远端路径白名单与参数引用，演练脚本消除通配绑定与 argv 明文凭据；补齐 `ConsoleRestServer` / `RemoteStateStore` / `RemoteMaterializationManager` 边界防护。

### Verification & Regression Guardrails

- **长效防回归防线**：新增全量命令注册表反射不变量测试（`CommandRegistryInvariantTest`）与语义行为测试（`CommandMetadataSemanticsTest`），以及固化边界回归套件（`AdversarialRegressionSuiteTest`），全仓 6 模块累计 **15,917 项 Java 单测 + 94 项前端 Vitest** 全绿、`6/6` JaCoCo 与 `SpotBugs High = 0`、`.trivyignore = 0`、远端 GitHub Actions **26/26 全绿**。
- **双 VPS 热路径性能回归复核（`v7.3.2` vs `v7.3.3`）**：`standard` / `compact` 常规热路径与 `redis-benchmark`、HDD `fsync=ALWAYS` 共 **13/13 吞吐路径全部正提升（`+0.06%` 至 `+23.84%`，零回退）**，10s 稳态与 HDD 强持久化 P99 全达标（`-22.14%` 至 `+0.13%`），单连接内存硬顶零突破；双云 `cloud-gate --quick` **9/9 全绿**（`essd_1c1g_short_limit` `5,644 ops/s, P99 3.00 ms, peak_rss 628 MiB, oom=0`）。
- **明确边界说明（`tiering-cluster` 状态维持 `Experimental`）**：本版本**未修改 `tiering-cluster` 核心分布式协议代码**，Helm Chart 默认关闭生产集群模式并保留 `Experimental` 提示；多节点分布式集群的深度安全与线性一致性加固留作后续 Stage 4–5 专项演进。

## [7.3.2] - 2026-12-22

### Added & Performance

- **cgroup v2/v1 零调参 Autopilot 与 12 档内存池对齐（Innovation A / [ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md)）**：
  - 新增纯 Java 零 JNI `CgroupMemoryDetector`、`MemoryBudgetPlanner`（7 级配置优先级）、4 级滞回 `CgroupMemoryAutopilot`（含 `BlockCache` 在线无 UAF 缩容与 `/metrics`/`INFO memory` 可观测）及 POSIX `deploy/resolve-jvm-opts.sh` 自动 `-Xmx`；
  - `DirectBufferPool` 升级 12 档含 headroom 槽位 + `2 KiB` 配对装箱，将 `BlockCache` 内部碎片率从 `~49.5%` 压降至 **`9.6%–10.0%`**；ESSD `512Mi / 1Gi / 2Gi`（`Swap=0`）零手动调参全部 **`0 OOM / 0 Err`**（`7,505 / 8,865 / 6,848 ops/s`），`1C1G` 战场 A 达 **`9,174.9/s / P99 3.89ms / 稳态 RSS 335.2 MiB`**，`2C2G` 抗扫描战场 B2 达 **`biz 8,114.1/s / P99 6.17ms / disk 256.9 MiB`**。
- **低内存冷盘 `pread`、Java 25 FFM `posix_fadvise` 与自适应 Compaction（Stage 3 / [ADR-0405](docs/adr/ADR-0405-low-footprint-cold-io-and-adaptive-compaction.md)）**：
  - 默认冷读切换无状态并发 `pread` + 懒加载启动（仅加载 Footer/Index/Bloom）+ 有界字节 `BlockCache` + `--profile=compact`（默认 `MALLOC_ARENA_MAX=2` + 紧凑 G1GC）；
  - Java 25 FFM 零 JNI 绑定 `posix_fadvise(POSIX_FADV_DONTNEED)`（严格 `firstVariadicArg(2)` 变参 ABI、非 Linux 安全降级、`ENOENT` 静默），并增补 `ColdFadviseExecutor` 异步去重与纯页缓存触顶前缀区间精准卸压（`32–80 MiB`）；
  - 落地早期 L0（`sst >= 4`）/ STCS / 墓碑占比 Compaction 与无锁 AIMD `AdaptiveCompactionRateLimiter`（按表数水位与前台 `walFsyncP99` 主动退让）。
- **抗扫描 S3-FIFO、非阻塞异步 WAL、纯 JDK 无锁 MPSC 与扁平冷索引（Stage 3.5 / [ADR-0406](docs/adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md)）**：
  - 根治 `BlockCache` `< 15%` 命中率准入死锁，落地 S3-FIFO 精确字节隔离 + `ColdReadDoorkeeper` 2-Hit 准入 + 原生 `(long, long)` Backward-Shift 开放寻址索引（`CacheKey` `109,982 → 0`）+ 4 原始数组扁平 `BlockIndex`；
  - 纯 JDK 25 `VarHandle` Vyukov MPSC `ShardQueue` + `AccessCounter` 阈值采样 + cgroup 核数对齐 EventLoop；`WALShard` `EVERY_SEC` 解耦为 `32 × 64 KiB`（1:1 池化）异步摘离队列 + 后台异步段尾 `forceRotate`；`2C2G` 预热稳态达成 `P=16 GET 1,038,284/s`、`P=1 GET 79.7K/s`、`P=1 SET 63.6K/s`、`P=16 SET` 前台 `FileForce=0`（`159.0K/s, P99 10.74ms`）。
- **公开发布级文档与治理基线**：重构 [README.md](README.md) 明确适用/不适用边界、真实云端对照与 RPO 持久性口径；沉淀双云 `scripts/cloud-gate.sh` 自动化门禁与 Post-Gate 云端排雷流程。

### Fixed & Security

- **单机持久化与冷热并发不变量（Stage 1 / [ADR-0403](docs/adr/ADR-0403-standalone-persistence-and-tiering-invariants.md)）**：收口 12 项冷热 RMW、墓碑落盘、两阶段重分片、`clear.epoch` 与归档水位不变量。
- **背压、协议兼容与安全边界（Stage 2 / [ADR-0404](docs/adr/ADR-0404-server-backpressure-protocol-compat-and-security-boundaries.md)）**：收口慢消费者背压截断、有序 ACL、`HELLO 3`/Pub/Sub/`SET NX PX`/`SCAN` 兼容与限频 WAL 错误指标。
- **发版前 8h Soak 验收与 4 项轻量边界加固**：8 小时 `1C1G / Swap=0` 混合长跑实测 `2.80 亿 ops / 15× kill -9` 零丢零损（`ERROR=0 / WARN=0`）；补充 `ColdStorageEngine.tableSlots volatile`（ARM64 安全发布）、`FsyncPolicy.NO` 慢路径 `ENOSPC` 自动自愈、`ShutdownManager` 超时有界 `KeyShardExecutor.join(500ms)` 与封口 WAL 段 `fadvise`；连续 3 轮双云 `cloud-gate` **`27/27` 全绿**（终版 `essd_1c1g_short_limit` `5,015/s, P99 3.21ms, peak_rss 634MiB`）。
- **零 CVE 例外安全更新**：将 `console-server` `tomcat-embed-{core,el,websocket}` 升级至 **`11.0.29`** 消除 **`CVE-2026-118028`**（CRITICAL），锁定基础镜像 `eclipse-temurin:25-jre-noble`，保持 `.trivyignore = 0`。

## [7.2.1] - 2026-12-15

### Fixed

- **单机长稳态 WAL 历史封闭段安全裁剪与三重一致性守卫（P0，`2e29289f` / `68f150e9`）**：
  - 根治未执行 `FLUSHALL` 时单机高写场景下历史封闭 WAL 段只增不删导致磁盘耗尽的 P0 缺陷：`WALManager.checkpoint(MemTable, IoAction)` 严格按「采集各分片安全低水位 → 执行冷层 `cold.flushPending()` 持久钩子 → 原子写盘并 `fsync` `checkpoint.bin`（含目录 `fsync`）→ 安全裁剪严格早于低水位段号的旧封闭段」执行，任一前置步骤失败均零裁剪且永不删活跃段；
  - `TieringReadStorageEngine.delete()` 与 `WALStorageEngine.deleteWithPostApplyHook()` 将冷层墓碑写入纳入同一 WAL `inFlight` 低水位令牌边界，杜绝并发 `checkpoint` 裁剪导致已删冷键复活；`FlushManager`、`TieringController`（覆盖 `ShutdownManager`）与 `PhysicalSnapshotCoordinator` 全面接线；
  - `WALShard.effectivePruneBoundaryLocked()` 同时守卫 `ADR-0377` S3 PITR 归档安全水位（`archivedThroughSeq + 1`）与新增的零 I/O `ConsistentSnapshotManager` 并发快照 `WALManager.WalSegmentPin`（遵循 `P1-07` 零 `L5a` 屏障约束），新增 `syncCompatCheckpointIfNotOlder()` 防止旧快照收尾回退覆盖较新 `walDir/checkpoint.bin`；
  - 新增 `WalCheckpointPruneFalsificationTest`（5/5 全绿），4 模块 `10,859` 项单测与 `SpotBugs High 0 bugs` 全绿，30s 含 `kill -9` 高写浸泡验证 4 分片均精准收敛为仅留 1 个活跃段（总 WAL `~47 MiB`、0 损坏）。

## [7.2.0] - 2026-12-15

### Added & Performance

- **Wave 11A — 集群内部 RPC 栈现代化、二进制安全 `TXN_GET` 与异步无冲突读（[ADR-0399](docs/adr/ADR-0399-cluster-rpc-epoll-binary-get-and-async-gateway-read.md)，[v7.2.0-wave11a-report.md](docs/benchmark/v7.2.0-wave11a-report.md)）**：
  - 新增 `NettyTransportFactory.openClientTransport()` 使集群内部 RPC 在 Linux 默认切至原生 `Epoll`（支持 `-Dtieringkv.cluster.rpc.transport=nio` 回退），自研零分配 `CoalescingFlushHandler`，`RpcClient` 精简为单 Future `PendingCall` + 25 ms 超时清扫 + `channelInactive` 快败 + `voidPromise()` + 包内零克隆 `RpcFrame`，`GatewayRuntime` 默认 `maxInFlight` 提至 `1024`（上限 `4096`）；
  - `BoundedVirtualKeyExecutor` 引入 RW-FIFO 条带协议与 `StorageEngine.getAsync()` SPI 实现 Gateway 无冲突 `GET` 异步直通（`--gateway-async-get=false` 可回退）；`CL_GET (c=64, P=8)` 达 **`344.7K ops/s`（`3.98×`、P99 `-75.7%`）**，Gateway 单操作分配 **`-73.6%`**，`VirtualThreadPinned = 0`。
- **Wave 11B — `MvccStorageEngine` O(1) 不可变版本链与集群物理清零预分配 WAL（[ADR-0400](docs/adr/ADR-0400-mvcc-o1-version-chain-and-preallocated-cluster-wal.md)，[v7.2.0-wave11b-report.md](docs/benchmark/v7.2.0-wave11b-report.md)）**：
  - `MvccStorageEngine` 升级不可变头插降序 `VersionNode` 单链（100% 无锁读、纯 `while` 迭代、O(1) `ConflictDetector` 与 `deleteVersion` 头弹短路、零克隆 `ByteKey.lookup`，写分配暴降 **`-97.1%`**，支持 `copy-on-write` 回退）；
  - `RegionCommitLog`（保持 `TKCL v1` 兼容 S3 PITR，封口/关闭/重开紧凑截断，迁至 `ReentrantLock` 实现三节点 `VirtualThreadPinned = 0.000 ms`）与 `txn-meta.log`（升级自描述硬件 `CRC32C` `TKML v2`，100% 兼容 v1，未封口全零尾半写帧精准自愈、其余严格 Fail-Closed）默认启用 `256 KiB → 1 MiB → 4 MiB` 64 KiB Direct 零块实写预分配，三节点 `ext4 fdatasync` 齐降 **`-59.5% ~ -69.1%`**，`CL_MSET_2PC (c=16)` 达 **`4,513.9 ops/s`（`2.56×`、P50 `3.469 ms` `-62.3%`）**，`c=64` 达 **`11.9K ops/s`**，`CL_SET_1R (c=16/64)` 达 **`10.9K / 25.3K ops/s`**。
- **Wave 11C — 单机 RESP2 零分配 `FastCommand` 管线与冷读零拷贝直写（[ADR-0401](docs/adr/ADR-0401-resp2-fast-command-pipeline-and-cold-read-zero-copy.md)，[v7.2.0-wave11c-report.md](docs/benchmark/v7.2.0-wave11c-report.md)）**：
  - `tiering-protocol` 新增 `FastRespCommand` 与 `new RespDecoder(true)` 顶层无损回卷直解（高频 `GET`/`SET`/`DEL`/`MSET` + 等价防 OOM 校验）；`CommandHandler` 落地零 Lambda `FastCompletion`、`AclPolicy`/`SlowLog` 零 `List` 重载、`KeyShardExecutor` 切为 `FastThreadLocalThread` 消除 `DirectByteBuffer.duplicate` 风暴，并在 `inFlightPerShard == 0` 且无在途写/事务时由 EventLoop 内联直写 `ResponseBuffer`；
  - `Block.findLiveValueCached` + `ColdValueCopier` 在 `BlockCache` 悲观 `StampedLock.readLock()` 内零拷贝直写独立池化 `RespEncodedBuf`/`ResponseBuffer`（严守 `P0-10` 零堆外 UAF 与 `PARANOID` 零泄漏，100% 等价墓碑/TTL/`WRONGTYPE`）；`SA_HOT_GET (c=64, P=16)` 达 **`6,352.7K ops/s`（`4.80×`、P50 `0.111 ms`）**、`P=1` 延迟 **`14 µs`**，`SA_COLD_GET_ZIPF (c=64, P=8)` 达 **`3,443.7K ops/s`（`3.84×`、冷层分配 `-99.8%`/op）**，`SA_HOT_MIX50` 达 **`1,083.4K`（相对 `v7.1.0` `+28.5%`）**，单操作分配降 **`-82.2% ~ -86.0%`**，同步压降集群网关 RESP 分配 **`-57.5%`**。
- **Wave 11D — 后台 Compaction I/O 限速、3 阶段无锁合并与便携纯 JDK 25 长稳态浸泡套件（[ADR-0402](docs/adr/ADR-0402-compaction-rate-limiter-and-vps-soak-suite.md)，[v7.2.0-wave11d-report.md](docs/benchmark/v7.2.0-wave11d-report.md)）**：
  - 新增纯 JDK 64 KiB 令牌桶 `CompactionRateLimiter`（`storage.compaction-rate-limit-mbps` 默认 `0` 零开销，`20.0 MB/s` 实测 `19.37 MB/s` 误差 `-3.1%`），`ColdStorageEngine` 全量合并升级 3 阶段无锁合并（Pin → 锁外限速 I/O → 重加锁原子安装 + 并发 `clear` 孤儿 `.sst` 即时清理），`TieringController` 接入独立 `compactionPool`（`< 200 ms` 优雅停机唤醒），合并期前台虚拟线程冷读 P99 由 `66.000 ms` 压降至 **`0.006 ms`（`-99.99%`）**；
  - `/metrics` 与 `INFO tiering` 新增 `tieringkv_compaction_throttled_ms_total`、`tieringkv_compaction_rate_limit_mbps`、`tieringkv_direct_pool_*` 与 `tieringkv_jvm_direct_buffer_used_bytes`；
  - 新增零外部依赖便携长稳态浸泡脚本 `scripts/vps-soak-test.sh`（内置 `SOAKV1` CRC32C 逐键指纹校验、CSV 指标采样与可选 `kill -9` 崩溃恢复全量回读验证）。

### Fixed

- **Wave 11A 集群数据正确性与并发修复**：原地复用 `TXN_GET_RESPONSE(27)` `[1B status][raw bytes]` 彻底消除非 UTF-8 原始字节静默损坏与空串 `""` 退化为 `nil` 缺陷；精准拦截 `RpcMessageType.ERROR` 响应并消除 `TxnParticipantClient` 在 EventLoop 线程上的 `Thread.sleep(10)` 阻塞；修复 `BoundedVirtualKeyExecutor.drainStripe` 遗留 ABA 竞态。
- **Wave 11D 浸泡实盘揪出并根治 2 项潜伏跨层 P0 丢活键缺陷（`fbcccc83`）**：
  - `ColdStorageEngine.writeTable()` 在 `L4` 写锁内写新 SSTable 前先调用 `flushPendingLocked(false)`，彻底杜绝更早 `cold.pending` 删除墓碑时间倒流覆盖新落盘活键；
  - `ColdStorageEngine` 新增严格无环 `L1.5(demotionLock)` 串行化 `FlushManager` 与 `MigrationScheduler` 并发降级写，并为 `FlushManager` 逐键清理补齐 `L3(keyLock)`，根治并发降级误写冷层墓碑。

## [7.1.0] - 2026-12-14

### Added & Performance

- **Wave 10A — 分布式集群有界化、有界虚拟线程网关与并行 2PC（[ADR-0394](docs/adr/ADR-0394-cluster-hardening-2pc-parallel-and-fdatasync.md)，[v7.1.0-wave10a-report.md](docs/benchmark/v7.1.0-wave10a-report.md)）**：
  - 全量有界化 `TransactionParticipant.states` / `TransactionLifecycleManager` / `TransactionMetadataState` 终态集合并接入周期性安全 MVCC GC；修正 `FileRaftLog` `IOException` 传播；
  - Gateway 升级 256 分条有界虚拟线程执行器 `BoundedVirtualKeyExecutor`（`VirtualThreadPinned = 0`）；并行化多 Region `prewrite`/`commit`/`rollback`，切换 `FileChannel.force(false)`（`fdatasync`），消除枚举克隆与 MVCC 拷贝风暴。
- **Wave 10B — 单 Region 1PC 快路径、Dekker Safe-TS 栅栏与在途 TSO 合批（[ADR-0395](docs/adr/ADR-0395-single-region-1pc-dekker-fence-and-tso-batching.md)，[v7.1.0-wave10b-report.md](docs/benchmark/v7.1.0-wave10b-report.md)）**：
  - 新增 `TXN_COMMIT_1PC (44/45)` 与 `TXN_TSO_BATCH (46/47)`；落地 Dekker Safe-TS 栅栏 + 最大 3 次 `STALE_TS_RETRY` 与严格 WAL-before-Apply，双盘 `block-device-chaos` 覆盖 `txn-meta` 与 `participant-a` 只读故障；提供 `tiering.txn.one-phase-commit` 一键回退。
- **Wave 10C — 128 KiB HeavyKeeper、无锁 `writeEpoch` 热缓存、4 KiB 堆外池与零拷贝（[ADR-0396](docs/adr/ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md)，[v7.1.0-wave10c-report.md](docs/benchmark/v7.1.0-wave10c-report.md)）**：
  - `AccessCounter` 升级 128 KiB 定长 `HeavyKeeper`（1M 扫描堆占用 `-99.2%`）；`HotKeyReadCache` 升级无锁 `writeEpoch` + 无锁 `minHotCount` 快拒与 1/32 采样（64T Zipf 读 **`32.62M ops/s` / `19.48×`**）；修正 `DirectBufferPool` 4 KiB 桶对齐（堆外 `-75.0%`），落地 `putOwned` 零拷贝（写分配 `-64.1%`）与冷层围栏剪枝。
- **Wave 10D — 64B Blocked Bloom、45B Footer v2、Block v2 LZ4 与分条 `StampedLock` BlockCache（[ADR-0397](docs/adr/ADR-0397-blocked-bloom-footer-v2-block-v2-lz4-and-blockcache-rwlock.md)，[v7.1.0-wave10d-report.md](docs/benchmark/v7.1.0-wave10d-report.md)）**：
  - 零第三方依赖实现 64B 缓存行对齐 `BlockedBloomFilter`（`10.5 bpk`，阴性探测 `+49.8%`、0 假阴性）、定长 45B Footer v2（100% 向前兼容 v1 SSTable 与 S3 PITR）、纯 Java `Lz4BlockCodec` + Block v2 前缀差分/SWAR/Restart 二分（冷盘 `-85.2% ~ -87.4%`，未命中 `0 B` 分配）；
  - `BlockCache` 升级高 4 位正交分片 + 64B 隔离 16 分条悲观 `StampedLock`（64T 同热块 **`24.26M ops/s` / `6.40×`**，P99.9 `-99.4%`）；支持 `TIERING_SSTABLE_FORMAT=v1` 秒级回退。
- **Wave 10E — 跨 Region 2PC Presumed Abort、同址 TSO 融合与有界批量异步 Finalize（[ADR-0398](docs/adr/ADR-0398-cross-region-2pc-presumed-abort-and-async-finalize.md)，[v7.1.0-wave10e-report.md](docs/benchmark/v7.1.0-wave10e-report.md)）**：
  - 跨 Region 2PC 压降至 `2×` 串行 `fdatasync` + 同址融合 `TXN_METADATA_DECIDE_COMMIT (52/53)` + 有界 `AsyncTxnFinalizer`（`16,384` 上限、`50 ms / 512` 合批、同步背压、指数退避重试、停机排空）；
  - 严守四条分布式一致性红线：过期孤儿锁 `TXN_METADATA_QUERY (50/51)` 原子落盘独立 `ROLLED_BACK` 墓碑防迟到 `DECIDE_COMMIT` 脑裂、`PREPARED` 重放严格 MVCC 幂等、`TransactionMetadataService.applyLocal()` 严格 WAL-before-Apply，及 `block-device-chaos` Phase B 跨 Region `MSET` 覆盖；提供 `--presumed-abort` / `--async-finalize` 独立开关。
- **全栈同机 16 场景 3 轮交替 A/B 对比实证（[v7.1.0-fullstack-comparison-report.md](docs/benchmark/v7.1.0-fullstack-comparison-report.md)）**：相对 `v7.0.2`，集群 `SET_1R (c=64)` **`37.94×`**、`MSET_2PC (c=64)` **`16.52×`**、`SET_1R (c=16)` **`13.75×`**、`MIX50 (c=16)` **`12.65×`**、`MSET_2PC (c=16)` **`5.30×`**、`GET (c=64, P=8)` **`2.06×`**，冷盘体积 **`-87.4%`**，单机热读流水线达 **`1.18M ops/s`（`+21.6%`）**。

### Fixed

- **发版前 P0 生产收口加固（`f0812b25`）**：
  - `MemoryManager.isOverLimit()` 堆兜底改由 `MemoryPoolMXBean` Old/Tenured 池 `collectionUsage`（首轮 Old GC 前回退 Old 池当前晋升占用，50 ms 节流采样），彻底根治 JDK 25 Generational ZGC 高吞吐年轻代瞬态垃圾引发的假 `OOM`；
  - `CommandHandler` 新增单连接流水线在途上限（默认 `4096`，`-Dtieringkv.server.max-inflight-per-connection` 可配）与 Netty `autoRead` 高低水位平滑反压；
  - `TieringKvServer.shutdown()` 监听与活跃连接关闭施加有界超时并在 `finally` 必然释放事件循环与 `shutdownLatch`，杜绝 EventLoop 异常终止后停机永久卡死。

## [7.0.2] - 2026-12-07

### Changed (`console-web`)

- **管理台全面视觉重构（Stitch 方案 B · Warm Studio Enterprise 现代企业浅色设计系统，规范见 [console-web/DESIGN.md](console-web/DESIGN.md)）**：
  - **暖调现代 Bento 体系**：以雪花石膏暖白画布（`#FAF9F6`）+ `14px` 微阴影悬浮 Bento 卡片替代旧版硬框网格，主操作按钮与交互选中态统一升级为经典钴蓝（`#2563EB`），移除所有纯黑按钮与 AI 模板装饰元素；
  - **标准无衬线排版与零外部字体**：全站常规界面与 ECharts 坐标轴切回 0 KB 本地标准无衬线系统栈 + `tabular-nums`（100% 满足 `nginx.conf` `font-src 'self'` CSP），仅在线终端与原始代码框保留等宽字体；
  - **6 维大地宝石语义指标色与丰富微可视化**：运行总览升级为 3×2 多色雕塑感 Bento KPI 卡片（钴蓝 QPS 微折线、翡翠绿 P50/P99 分位微标签、暖琥珀内存水位条、陶土橙实时 SVG 环形缓存命中率仪、靛蓝键空间热冷占比条与零错误指示）、三色无框冷热分层存储内卡（含 Flush / Compaction / 冷迁后台任务摘要）与 4 组异色 ECharts 趋势图；
  - **全站 14 个路由视图一致升级**：居中现代登录卡片（保留 OIDC PKCE 单点登录与全量 `data-testid`）、集群拓扑 6 色 Percolator 2PC 实时事务卡与 K8s 联邦固定操作列、备份与恢复 4 色 PITR 时间窗摘要、API Key 读写分色 Scope 标签与底部最小角色参考矩阵；
  - **严格工程与双分辨率验收**：`eslint` 零警告、`vue-tsc` 零报错、`Vitest` 94/94 全绿（含 35/35 WCAG 2.1 AA `≥ 4.5:1` 令牌对比度与 `≥ 12px` 字号下限、`chartTheme.ts` 1:1 同步）、`echarts` 产物 `537.62 kB < 600 kB`、真机浏览器 `1440×900` & `1280×800` 双分辨率实渲染走查零溢出，以及远端 26/26 CI（含 9 套 Playwright E2E 与 Trivy 0-CVE）一次全绿。

## [7.0.1] - 2026-12-07

### Performance

- **JFR 画像驱动五项单点热点优化（真实 Linux 6.18 `ext4` 三轮交替 A/B 实证，完整报告见 [v7.0.1-jfr-optimization-report.md](docs/benchmark/v7.0.1-jfr-optimization-report.md)）**：
  - **`ConnectionContext` 线程本地 `Holder` 复用**（`tiering-server`）：消除每命令 `ThreadLocal.remove()/set()` 引发的 `ThreadLocalMap$Entry` 分配风暴（`12.3% / 1,616 MB → 0.0%`，Self CPU `3.2% → 0.0%`，整机总分配 `-8.8%`）；
  - **`HotKey` 热路径零分配探针与同窗无锁原位递增**（`tiering-storage`）：新增 `HotKeyBytes` 线程本地探针 + AVX2 缓存哈希、`HotKeyEntry` 同窗 `AtomicLong` 原位递增、`AccessCounter` 无锁 `CHM.get` 快路径（严守 `maxEntries` 上限）、消除 `HotKeyReadCache.get()` 重复 `isHot` 查询与 `isEmpty` 短路；`HeapByteBuffer` 分配 `14.2%+ → 0.0%`，单请求总分配 `-24.9%`，`HotKeyReadCache` 净 CPU 降 `55.1%`，`MIX50 c=64 P=16` 吞吐 `+21.0%`（峰值 `842k ops/s`，背压误拒归零），`GET c=64 P=16` 峰值达 `1.118M ops/s`；
  - **冷读零拷贝 `BlockCache.query` + `KeyValueEntry.fromOwned`**（`tiering-storage`）：分片锁内直接对池化 `DirectByteBuffer` 只读视图执行 `Block.findEntry`（池化堆外缓冲绝不逃逸分片锁边界，100% 保留 `v6.5.1 P0-10` 零 UAF 保证）并消除 `Block.findEntry/decode` 二次 `clone`；场景 2 整机分配 `-58.4%`（`11,350 → 4,719 MB`），`BlockCache.get` 分配 `34.1% → 0.0%`，ZGC 停顿次数 `-52.9%`，冷读 CPU `-54.4%`，`MIX80` P99.9 `-28.7%`；
  - **分布式集群 `RpcMessageType` O(1) 查找表 + 异步 `fsync` RPC + 双侧 Group Commit**（`tiering-cluster`）：`RpcMessageType.fromWire()` 静态数组替换 `values()` 枚举克隆（Participant `23.0%` / Gateway `10.3%` / Metadata `8.3%` 分配全部清零）；`MultiRaftEndpoint` 将 `TXN_METADATA`/`TXN_COMMIT` 卸载出 Netty EventLoop；`TransactionMetadataService` 与 `RegionCommitLog` 双侧实现严格 Leader-Follower Group Commit 合并单次 `fsync`（100% 保持返回即落盘与 `ADR-0350` `ENOSPC` 真实失败语义）；四节点分布式 `SET c=16` 吞吐 `+77.7%`（`157 → 279 ops/s`，P50 `-47.4%`）、`MIX50 c=16` `+92.7%`（`301 → 580 ops/s`，P50 `-53.6%`）；
  - **`console-server` `jarmode=tools` 解压布局与 JDK 25 JEP 514 AOT Cache 就绪**（`console-server/Dockerfile`）：在 `$BUILDPLATFORM` 构建期解压 Spring Boot JAR（零 QEMU 跨架构安全），即刻降低稳态 `VmRSS -4.3%`，且生产环境无需重打镜像即可通过 `JAVA_OPTS` 启用 JEP 514 AOT Cache 实现冷启动 `-48.1%`（`6.66s → 3.45s`）与 RSS `-8.2%`。

### Fixed & Verified

- **根治 `ConcurrencyBenchmarkTest.shardedBeatsSingleExecutor` 4-vCPU 抖动**：改为预填充 16K 键 + 预编码键表 + 按 CPU 核数自适应分片与 3 轮中位数对比（实测恢复至 `1.23x`）；
- **完成 `v7.0.0` 跨特性组合栈 A/B 零 Mock 全链路验收**（[v7.0.0-combo-connectivity-report.md](docs/testing/v7.0.0-combo-connectivity-report.md)）：实证 TLSv1.3 + AUTH + Dex OIDC PKCE + HA Nginx SSE + `tkv_` API Key RBAC + `io_uring_direct` WAL + RustFS S3 PITR 毁容恢复 100% 字节一致、默认 Docker Seccomp 双栈静默降级、跨副本 `1,290 ms` 主动踢断活跃 SSE；
- **网络传输选型实证备注**：Linux 6.18 高并发流水线（`GET c=64 P=16`）压测再次印证网络层默认 `epoll`（稳跑 `1.04M–1.11M ops/s`、`0` 错误）为最优稳态选择，`netty-incubator-transport-native-io_uring` 继续保持显式 Opt-in（WAL 持久化层则采用纯标准 Java 25 FFM `wal.io-mode=io_uring_direct`）。

## [7.0.0] - 2026-12-07

### Changed (Breaking)

- **Wave 9A — JDK 25 LTS 运行基线跃迁与 JEP 519 数据驱动评估（`ADR-0392`）**：
  - 最低 Java 运行与构建基线由 JDK 21 升级至 **JDK 25 LTS（Classfile v69）**（JDK 21 存量用户长期维护分支已从 `v6.9.0` 切出至 `release/6.9`）；
  - 全仓工具链升级至 Classfile v69 兼容版本：`jacoco-maven-plugin 0.8.15`、`spotbugs-maven-plugin 4.9.8.5`（保持 `spotbugs-high` 零豁免）、`maven-shade-plugin 3.6.2`、`maven-compiler-plugin 3.16.0`、`maven-surefire-plugin 3.6.1`、`maven-dependency-plugin 3.10.0`；
  - 全量容器基础镜像升级为双架构 `maven:3.9-eclipse-temurin-25` / `eclipse-temurin:25-jre`（显式补装 `curl` 保持健康检查兼容并维持 Trivy 0-CVE 零例外）；全仓移除已废弃的 `-XX:+ZGenerational` 并显式声明 `--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow`；
  - 完成 JEP 519（`-XX:+UseCompactObjectHeaders`）630K 键 `MemTable`（ZGC `-5.0%` 堆 / `+16.6%` PUT / `+4.8%` GET）与 `console-server`（G1GC `-7.8%` 堆 / `+4.1%` 启动耗时）控制变量实测（[v7.0.0-jdk25-compact-headers-report.md](docs/benchmark/v7.0.0-jdk25-compact-headers-report.md)），依门禁保持默认关闭（Opt-in）。

### Added

- **Wave 9B — 纯标准 Java 25 FFM 跨分片集中式 `O_DIRECT` `io_uring` WAL 引擎（`ADR-0393`）**：
  - 零第三方 native 依赖、零 `--enable-preview` 实现双架构（`linux/amd64` `O_DIRECT=0x4000` + `linux/aarch64` `O_DIRECT=0x10000`，SQ/CQ 环 `VarHandle.getAcquire`/`setRelease` 内存屏障）`IoUringNative` 与集中式零锁 `L6` 提交环 `IoUringWalSubmitter`；
  - 显式 Opt-in（`wal.io-mode: io_uring_direct`，默认保持 `auto`），启动期执行 Level 1（OS/架构/Native 权限/`io_uring_setup` `ENOSYS`/`EPERM`/`ENOMEM`/`mmap`）与 Level 2（伪直写 FS 检测 + 真实 4 KiB `O_DIRECT + RWF_DSYNC` 探针写清理）两级校验，不满足时清理全部原生资源、单条结构化 `WARN` 无感降级标准 NIO；
  - 环线程 `finally` 反永久挂起守卫确保任意异常或关闭时唤醒全部在途与排队分片写线程；`ALWAYS` 合并为单 SQE `IORING_OP_WRITE(RWF_DSYNC)` 原子落盘，100% 兼容 `L5a/L5b`、`P1-07` 零 I/O 写屏障、`WALReader` 与 `WalArchiver` 零尾剥离；
  - `INFO persistence` 与 Prometheus `/metrics` 新增 `wal_io_mode_configured`、`wal_io_mode_active`、`wal_io_fallback_reason`、`wal_iouring_submissions_total`、`wal_iouring_sqes_total`、`wal_iouring_avg_batch_size`、`wal_iouring_ring_depth` 指标；
  - 真实 Linux `ext4` 16 分片 `WALManager ALWAYS` 3 轮交替压测达成 **`17,002 ops/s`**（相对 NIO `4,412 ops/s` **`+285.4%` / `3.85×`**，P50 **`-75.3%`**、P99 **`-69.4%`**，平均批聚合 `12.96 SQE/enter`，见 [v7.0.0-iouring-wal-benchmark-report.md](docs/benchmark/v7.0.0-iouring-wal-benchmark-report.md)）。

## [6.9.0] - 2026-12-07

### Added

- **Wave 8A — 细粒度零明文 API Key RBAC 与全量审计（`ADR-0389`）**：
  - 新增 Flyway `V17__oidc_and_api_keys.sql`（`sys_api_key`、`sys_oidc_auth_state` 及 `sys_user` OIDC 联邦列，兼容 MySQL 8 / H2）；
  - API Key 采用 `tkv_<8B62>_<43B64U>`（256-bit CSPRNG），仅创建瞬间返回一次明文，库内仅存前缀与单向 SHA-256 哈希并以常量时间 `MessageDigest.isEqual` 校验；
  - 新增 Default-Deny `ApiKeyScopeEnforcementFilter` 覆盖全量 17 组 Controller 与 `/actuator/prometheus`（放行 `SCOPE_metrics:read`），对 `/api/v1/users/**`、`/api/v1/api-keys/**`、`/api/v1/auth/password`/`logout`/`oidc/**` 永久硬阻断（`40301`），支持即时吊销、属主降权/禁用联动与全量审计（`API_KEY_CREATE`/`REVOKE`/`DENIED`）。
- **Wave 8B — 零新增依赖 OIDC/OAuth2 PKCE (S256) SSO、`HttpOnly` Cookie 严格边界 CSRF 与控制台 UI（`ADR-0390`）**：
  - 基于纯 JDK 21 `HttpClient` + 既有 `jjwt 0.13.0` / Jackson 3 实现 `OidcClient`（保持 Trivy 0-CVE 零例外），强校验非对称签名白名单（拒 `alg=none` 与 `HS*` 算法混淆）、`iss`/`aud`/`azp`/`exp`/`nonce`、单飞 JWKS 轮换刷新及嵌套点分 `groupsClaim`；
  - `OidcAuthService` / `OidcController` 实现多副本 DB 原子单次消费 `state`、`tk_oidc_tx` 防 Login CSRF、默认 `unmapped-role-policy=DENY`、防撞名劫持本地账号、角色变更即时吊销令牌与 SSE，以及 `OidcConfigValidator` + `ProductionConfigGuard` Fail-Closed 启动门禁；
  - 回调签发 `HttpOnly; SameSite=Lax` `tk_console_session` + `XSRF-TOKEN`（URL 与 `localStorage` 全程零令牌）；`CookieCsrfFilter` 严格仅对 Cookie 认证写请求执行双重提交校验（`40302`），对 `Bearer` 与 `X-API-Key` 免除；
  - `console-web` 补齐 `withCredentials` + `X-XSRF-TOKEN`、`useEventStream` Cookie 模式 SSE、`LoginView` SSO 动态入口及 Precision Light 风格 `ApiKeysView`（343 项后端测试 JaCoCo 全门禁 + SpotBugs 0 High + 94 项 Vitest）。
- **Wave 8C — Helm OIDC Fail-Closed 门禁与真实 CNCF Dex `v2.45.1` 端到端 CI（`ADR-0391`）**：
  - Helm Chart 新增 `consoleServer.oidc.*`、`console-oidc-secret.yaml`、`CONSOLE_OIDC_CLIENT_SECRET` 强制 `secretKeyRef` 注入及 `_helpers.tpl` 四重 Fail-Closed 模板守卫（`helm-and-observability-lint` 全覆盖）；
  - 新增 `deploy/console/dex-e2e-config.yaml`、`docker-compose.oidc-e2e.yml`、`scripts/console-oidc-apikey-e2e.sh` 与并行 CI Job `docker-compose-oidc-e2e`（真实 CNCF Dex `v2.45.1` 全栈验证，总 CI 扩至 26/26）。

### Fixed

- **混沌测试切主防抖**：`ChaosValidationTest.replicaRestartCatchesUp` 改用 `putThroughLeader` 消除 2-vCPU CI Runner 持久化 fsync 导致的瞬时 `not leader` 抖动。

## [6.8.0] - 2026-12-07

### Added

- **Wave 7A — 全局单调持久化 TSO、Safe-TS 分布式一致快照与 S3 清单原子提交（`ADR-0386`）**：
  - `MetadataRuntime` 新增 `PersistentTsoAllocator`（PD 3s 安全窗口持久化 `tso.state` + `fsync`，严格 `batch=1` 按需授时，`TimestampOracle.remote` 严禁跨 Gateway 批量预取）；
  - `TransactionParticipant.checkpoint(CheckpointRequest)` 新增有界 Safe-TS 锁排空（仅等 `startTS <= safeTs`，超时 Fail-Closed 返回 `LOCK_WAIT_TIMEOUT`，不阻塞新写）；`ParticipantRuntime` 升级为带尾部 32B SHA-256 的 `TKVS v2` 快照并流式上传至 `ArchiveStore`；
  - 新增 `ClusterArchiveConfig`、`ClusterSnapshotManifest`（含规范化 `manifestSha256`）与两阶段 `ClusterSnapshotCoordinator`（全量 Region 上传且摘要核验通过后最后 Put-Once 写入 `cluster-manifest.json`，防脏读）。
- **Wave 7B — Per-Region Commit Log 连续归档、Gateway PITR 控制面与两阶段离线恢复器（`ADR-0387`）**：
  - 新增 `RegionCommitLog`（`TKCL v1` CRC32 帧校验 + `fsync` + `ParticipantRuntime` 启动本地快照后自动重放）、`RegionCommitLogArchiver`（先 `.clog` 后 `.meta.json` 不可变归档）与 `MetadataDecisionArchiver`（`TKMD v1` 归档 `PREPARED`/`COMMITTED` 全量决策）；
  - 新增 `TXN_PITR_FLUSH(42)` 异步卸载 RPC、Gateway `@admin` 命令 `CLUSTER.TSO` / `CLUSTER.PITR.FLUSH` 与 `INFO pitr`；
  - 新增 `ClusterPitrRestorer`（离线洁净门禁 + 跨 Region 2PC 边界裁决前滚补全或 Fail-Closed 整笔排除 + 比特级幂等 `TKVS v2` 落盘）、`ClusterPitrRestoreCli`（严禁 CLI 明文 S3 凭据）与 `scripts/cluster-pitr-restore.sh`。
- **Wave 7C — Helm 集群 PITR 一等配置、单一权威 TSO 路由与真实 RustFS `kind` E2E（`ADR-0388`）**：
  - Helm Chart 新增 `tieringKv.cluster.tsoNode`（默认锁定 `<fullname>-meta-0.<fullname>-meta` 注入 `--tso-node`）、`tieringKv.cluster.pitr.*`、`tiering-kv-cluster-pitr-secret.yaml`、`tiering-kv.validateClusterPitr` Fail-Closed 守卫及三工作负载统一环境变量注入；
  - 新增 `scripts/helm-cluster-pitr-kind-e2e.sh` 与并行 CI Job `helm-cluster-pitr-kind-e2e`（真实 `rustfs/rustfs:latest` + 真实 PVC + TLS/AUTH + 灾难注入 + 非 root K8s 离线 Restore Job + 100% 灾前精确核验，总 CI 扩至 25/25）。

### Fixed

- **Netty `EventLoop` 阻塞型快照/刷新死锁**：`MultiRaftEndpoint.handleAsync` 将 `TXN_CHECKPOINT` 与 `TXN_PITR_FLUSH` 卸载至守护线程池 `blockingRpcExecutor`（30s 超时、0 重试），根治锁排空等待阻塞同连接后续 `PREWRITE`/`COMMIT` 帧的并发死锁。

## [6.7.0] - 2026-12-07

### Added

- **Wave 6A — Helm 数据面 TLS/mTLS & AUTH 与控制面最小权限 CA 自动引导（`ADR-0383`）**：
  - `GatewayRuntime` 补齐 `--password / TIERING_PASSWORD` 与 `--tls-* / TIERING_TLS_*`（含 mTLS `ca-path` Fail-Closed 校验）及四参 `startServer` 重载；
  - Helm Chart 新增 `tieringKv.auth.*`、`tieringKv.tls.*`、`tiering-kv-auth-secret.yaml` 与 `_helpers.tpl` 三重 Fail-Closed 模板守卫（TLS 缺 `existingSecret` / mTLS 缺 `caKey` / AUTH 缺 `existingSecret` 与 `password` 均硬阻断 `fail`），数据面以 `defaultMode: 0440` 挂载 TLS Secret，`console-server` 通过 `secret.items` 最小权限仅挂载公钥 `caKey`；
  - `BootstrapDataInitializer` 支持非破坏性幂等加密同步引导实例口令、TLS 开关与经 `RespClient.validateCaCertPem` 校验的自定义 CA（未配置环境变量时绝不覆盖管理员手工配置）。
- **Wave 6B — Operator 零依赖 Prometheus `/metrics`、真实 TLS+AUTH 验证与分布式 `mode=cluster` Helm E2E（`ADR-0384`）**：
  - 新增 `OperatorMetrics` 并在 `OperatorHealthServer` 注册 `:8088/metrics`（Prometheus 0.0.4），由 `TieringKVOperator` 实时采集调谐成功/失败计数、耗时、选主状态、纳管集群数、活跃锁与动作分类计数；
  - Helm 补齐 Operator `Service`、`ServiceMonitor` 及 `TieringKVOperatorReconcileErrors` / `TieringKVOperatorNoLeader` 告警规则（同步至 `deploy/observability/prometheus-alerts.yaml`），`kind-operator-e2e.sh` 实测抓取 `:8088/metrics`；
  - `scripts/helm-kind-e2e.sh` 升级为 RFC 5280 自签 CA + PKCS#8 TLS + AUTH 真集群握手与 `console-server` 最小权限 CA 实测探测（`POST /api/v1/instances/{id}/probe` 返回 `UP`）；
  - 新增 `scripts/helm-cluster-kind-e2e.sh` 与独立并行 CI Job `helm-cluster-kind-e2e`（`3 Meta + 2 Storage + 1→2 Gateway` + PDB + Gateway TLS/AUTH + 跨 Region 20 键读写与在线扩容）。
- **Wave 6C — `amd64/arm64` 双架构零 QEMU 编译、OCI Helm Chart 发布与基准门禁加固（`ADR-0385`）**：
  - 全量 4 套 Dockerfile 启用 `FROM --platform=$BUILDPLATFORM ... AS build` 零 QEMU 编译；
  - `.github/workflows/test.yml` 新增独立并行 `multiarch-build-check` 干跑 4 镜像 `linux/amd64,linux/arm64`（与单架构 Trivy `container-image-scan` 隔离，总 CI 扩至 24/24）；
  - `.github/workflows/release.yml` 升级为 `linux/amd64,linux/arm64` 双架构 GHCR Manifest List 推送 + `oci://ghcr.io/holylaw7/charts` Helm Chart 发布 + GitHub Release `.tgz` 资产附带。

### Fixed

- **发版基准门禁防抖**：`DistributedProductionBenchmarkTest` 调整 `LeaderElection(300, 150)` 并新增 `putWithLeaderRetry` 吸收 2-vCPU CI Runner 瞬时 Raft 切主，`release.yml` Benchmark 步骤启用 `-Dsurefire.rerunFailingTestsCount=1`。

## [6.6.0] - 2026-12-06

### Added

- **Wave 5A-1 — Helm 生产全参数补齐与 Operator 留存接线（`ADR-0381`，关闭 `P1-34`）**：
  - 新增 `console-server-backup-pvc.yaml`、`tiering-kv-archive-secret.yaml` 与 `tiering-kv-pdb.yaml`：单副本本地备份默认创建 PVC、多副本本地备份无 `existingClaim` 时模板 `fail` 硬阻断、`storageType=s3` 时严禁创建闲置 PVC；
  - 透出 Wave 4 全能力一等 Helm 入口（`tieringKv.transport`、`wal.*` & S3 归档、`security.jwtCache.*`、`stream.*`、`kubernetes.fanoutTimeoutMs`/`allowedApiCidrs`、`database.maxPoolSize`/`schedulingPoolSize`、`rewriteBatchedStatements=true`、`existingSecret` `optional` 键与集群模式 `persistence.enabled: false`）；
  - `K8sActionApplier` 将 CRD `spec.backupRetentionHours` 接入备份 `CronJob`/`Job` `ttlSecondsAfterFinished` 并纳入 `isCronJobInSync` 幂等比对；升级 `scripts/version-check.sh` 至 `grep -Fq` 校验 17 份版本文件。
- **Wave 5A-2 — 真实 `kind` Helm 全生命周期 E2E 门禁（`helm-kind-e2e`，CI 扩至 22/22）**：
  - 新增 `scripts/helm-kind-e2e.sh` 与并行 CI job `helm-kind-e2e`，覆盖 MySQL 8 → `helm install --wait`（`prod` + RO-FS + PVC + `NetworkPolicy`）→ RESP/BGSAVE + Console 登录/SSE/匿名拦截 → `helm upgrade --wait` 滚动更新验证 → `helm uninstall --wait`。
- **Wave 5B-1 — `K2-b` 盘侧 `io_uring` FFM PoC 实测与 `NO-GO` 归档（`ADR-0382`）**：
  - 在真实 Linux `6.18.33` `ext4` 完成含 `O_DIRECT` 控制变量隔离的纯 Java FFM `io_uring` 实测（`docs/benchmark/v6.6.0-disk-iouring-poc-report.md`）；因透明替换 `LogSegment` 缓冲态退化 `9%–58%`、单分片 `O_DIRECT` 未达 `+15%` 门槛且 JDK 21 FFM 仍处 `--enable-preview`，正式裁定 `NO-GO` 留待 `v7.0`（JDK 25 LTS + 跨分片集中式 `O_DIRECT` 提交环）。

### Changed

- **Wave 5B-2 — `P1-07` `L3` 写屏障零磁盘 I/O 重构（`ADR-0376` 演进）**：
  - `WALShard` 拆分为严格单向 `L5a(ioLock) → L5b(shardLock)` 双锁（保持 7 层无环锁 DAG），`WALManager.runUnderConsistentCutBarrierTimed` 改调 `captureCutPositionNoIo()` 在 `L3[0..255]` 内以 O(1) 零磁盘 I/O 摘离 `stageBuffer` 入严格 FIFO `pendingFlushes` 队列并精确预测跨段滚动 `rotateAfter`；
  - `ConsistentSnapshotManager` Phase 2 在提交快照前通过 `wal.flushPendingCutBuffersAndForce()` 仅持 `L5a` 按 FIFO 校验 `(expectedSeq, expectedStartOff)` 字节级一致并完成 `fdatasync`；稳态 16 分片并发 `BGSAVE` 写屏障 `42–93 µs`，200ms 模拟慢盘 + 精确跨段边界 + 紧随 `FLUSHALL` 7/7 证伪测试全通（`docs/benchmark/v6.6.0-kernel-io-and-barrier-report.md`）。

### Fixed

- **真实 `kind` Helm E2E 首次实装捕获 3 项生产缺陷**：全量 Helm 模板整数插值收口 `| int64` 根治 Go `float64` 科学计数法（如 `"1.8e+06"` 导致 Spring Boot `Long` 绑定崩溃）；`tiering-kv` StatefulSet 在 `readOnlyRootFilesystem: true` 下补齐可写 `/app/logs` `emptyDir`；`GlobalExceptionHandler` 为 `NoResourceFoundException` / `NoHandlerFoundException` 返回干净 `HTTP 404 (40400)` 消除 `prod` 禁用 springdoc 后 `/v3/api-docs` 误报 `500`；同步修复 `console-web` `dompurify` 传递高危漏洞。

## [6.5.2] - 2026-12-02

### Fixed

- **Wave D1 — 控制面 HA 可靠性、安全边界与前端修复（16 项：`P1-12`/`15`/`17`–`25` + 5 项高价值 P2 + Flyway `V16`）**：
  - **跨副本 SSE 吊销主动断连与 `V16` 索引优化**：`DashboardSseHub` 绑定用户 `tokenVersion`，在登出/改密/禁用/变更角色/删号提交后即时断开本副本全部 SSE 连接，并在 20s 心跳批量复核 DB 主动切断对端 HA 副本已吊销连接（`P1-17`）；新增 Flyway **`V16__metric_point_instance_id_idx.sql`** 建立 `metric_point(instance_id, id)` 组合索引（兼容 MySQL 8 与 H2），消除 HA 备副本 SSE 尾随全索引扫描（`P1-20`）；
  - **IP 固定（IP-Pinned）联邦 K8s 客户端与缓存隔离**：新增 `PinnedK8sHttpClient` 直接将 TCP/TLS(SNI) 套接字连接至 `K8sEndpointGuard.verifyForRequest` 解析的已校验 IP，根治二次 DNS 解析引发的 DNS Rebinding TOCTOU 窗口；`K8sTargetClientCache` 改用原子 `compute` 与非阻塞关闭并在事务提交后驱逐及跨副本对账清理（`P1-21`）；
  - **审计防丢弃与纯字面量 IP 解析**：`ClientIpResolver` 改用纯 Java IPv4/IPv6 字面量解析（0 DNS 查询）；`AuditService` 统一接入 `ClientIpResolver`、按列宽截断防伪造超长 XFF 丢审计、转义 CSV `"`/`\r` 及 LIKE 通配符（`P1-18`）；
  - **备份事务解耦、配额与线程池防饥饿**：`BackupRetentionService` 将 S3/本地存储 I/O 移出 DB 大事务、`claimDeletion` 覆盖过期 `FAILED` 记录且手动删备份遇存储失败显式返回错误；`BackupCapacityService` 预建 `REQUIRES_NEW` 锚点消除 InnoDB gap-lock 死锁，`AsyncConfig.backupExecutor` 改用 `AbortPolicy`（满载返回 `429` 不阻塞 Tomcat 线程），定时备份租约扩至 `60s` 并原子认领（`P1-22`/`P1-23`）；`MonitorService.markStatus` 改为定向 `@Modifying UPDATE` 消除 detached 全行覆盖与复活已删实例（`P1-19`）；
  - **防连接池自死锁、错误脱敏与 RBAC/审计补全**：HikariCP 默认池容扩至 `20`、定时线程池扩至 `8`，移除 `KeyspaceService` RESP 写方法外层 `@Transactional`；`GlobalExceptionHandler` 脱敏 500 内部信息并将非法 JSON/参数类型错映射为 `400`；校验告警重名（`409`）、非有限阈值（`400`）与 `email` `@Size(max = 128)`（同步更新 `docs/api/openapi.json` 与 `schema.d.ts`）；为 `TerminalController.history` 补加 `@PreAuthorize("hasAnyRole('ADMIN','OPS')")`、为 `BackupController` 删除/清理补加审计日志（`P1-25` + P2）；
  - **前端可靠性与展示修正**：修复 `SlowLogView`“带入终端”重复拼接命令名（`P1-12`）、`useEventStream` 遇 `401` 自动登出并解绑全局 `visibilitychange` 监听（`P1-15`）、`BackupsView` 异步卸载后定时器泄漏与重入保护（`P1-24`）、`DashboardView` 纳管实例表运行时长错列与 `infoSections` `'Transaction'` 段落映射。
- **Wave D2 — 存储内核资源边界、Operator 幂等性与脚本卫生（10 项：`P1-02`/`05`/`09`/`10`/`11`/`29`/`32`/`35` + `P2-02` + `P1-07` 边界文档）**：
  - **存储快照、归并视图与异常路径资源回收**：`ConsistentSnapshotManager` 将 `default.vidx` 兼容同步纳入 `checkpointLock` + `clearEpoch` 校验（`P1-02`）并将快照留存淘汰改为按单调序列号排序防时钟回拨误删（`P1-11`）；`UnionStorageIterator` 过滤热层墓碑及被遮蔽冷键、`TieringReadStorageEngine.size()` 消除同键覆盖双算（`P1-05`）；修复 `S3ArchiveStore` 建桶失败漏关 `HttpClient` 且为非 `us-east-1` 补全 `<LocationConstraint>` XML；修复 `ColdStorageEngine.iterator()`（及截断 `.sst` 抛出 `ColdCorruptionException`）、`WALReader`、`AccessCounter`（默认 100k 有界容量）、`TieringController`/`FlushScheduler`、`LogSegment`、`RpcServer` 与 `NettyClusterGateway` 异常路径句柄/线程组泄漏（`P1-09`）；
  - **边界 DoS/溢出与跨文件系统健壮性**：`RespDecoder` 增加 32 层数组嵌套上限防 `StackOverflowError` DoS、`ScanCommand` 防止 `from + count` 整数溢出、`KeyValueEntry` 超长 TTL 饱和截断至 `Long.MAX_VALUE`、`CheckpointManager` 增加 2 GiB 与损坏长度校验、`TieringConfig.validate()` 补齐端口/线程/TLS 路径校验（`P1-10`）；`ShardWorker` 恢复中断标志位，`MigrationLog`/`VectorIndexFile` 补齐 `AtomicMoveNotSupportedException` 回退且 `MigrationLog.compact()` 保证失败不遗留关闭流（`P1-11`）；
  - **Operator 漂移自愈与零写风暴**：`OperatorPlanner` 与 `TieringKVReconciler` 纳入 `gatewayReplicas` 漂移恢复；`K8sActionApplier.upsertBackupCronJob` 与 `TieringKVOperator.reconcileNow` 增加稳态比对，跳过无变更的 `CronJob.edit()` 与 `updateStatus()` 消除 5s resync etcd 写风暴（`P1-29`）；修复 `ConsoleRestServer` 线程池关闭、`CredentialProbe` `HttpClient` 关闭及中断标志保留与 `TieringKVOperator` 托管生命周期端口冲突清理（`P1-32`）；
  - **Compose / 脚本与 ADR 文档收尾**：`deploy/console/docker-compose.yml` MySQL 健康检查改用 `MYSQL_PWD` 消除命令行密码暴露；加固 `kind-e2e.sh`（不盲覆 Secret、RESP 响应校验与退出清理）、`sbom.sh`、`verify-s3-pitr-smoke.sh`（去冗余 `chmod 777` 与多网络解析修复）与 `kind-operator-e2e.sh` 信号清理（`P1-35`）；同步更正 `ADR-0378` 归档指标字段名（`P2-02`）并在 `ADR-0376` 记录 `P1-07` `L3` 尾刷边界。

## [6.5.1] - 2026-12-02

### Fixed

- **Fix Wave A — 数据完整性、WAL/Snapshot/PITR 与迁移持久化（18 项，含 `P0-01`–`09`/`14`/`15`/`16`/`18` 与提拔 `P1-01`/`03`/`04`/`06`/`14`）**：
  - **冷迁移与 SSTable 编解码可靠性**：修复 `MigrationScheduler` 单键迁移仅删热层未同步落盘冷 SSTable 的丢失窗口（`P0-01`）；修复 `SSTableWriter`/`SSTableReader` 空字符串值编解码歧义与新建段父目录 `fsync` 缺失（`P1-03`/`P1-04`）；修复 `LogSegment.append()` 关闭态竞态 NPE 与 `WalArchiver` 磁盘缺号静默跳过问题；
  - **WAL 分片重分片、Checkpoint 截断与 PITR 闭环**：收紧 `ShardedRecoveryManager` 跨分片序列号归并排序与孤儿 `.log`/跨 `clearEpoch` Fail-Closed 校验（`P0-03`/`P0-04`/`P0-05`）；修复物理快照/PITR 重放对过期键漏写冷墓碑与向量索引残留（`P1-01`）、`S3ArchiveStore` 异常体读取与 SigV4 规范化边界、`SnapshotArchiver` 清单原子性及 `PitrRestoreCli` 恢复前残留清理（`P0-06`–`09`/`14`–`16`/`18`）。
- **Fix Wave B — 堆外内存安全、并发反压与控制面纵深安全（8 项，含 `P0-10`/`11`/`12`/`13`/`17` 与提拔 `P1-08`/`13`/`16`）**：
  - **存储堆外 UAF 与 `CRITICAL` 反压防死锁**：`BlockCache.get()` 在锁内将命中数据拷贝至独立堆内字节数组后再释放锁，根治缓冲池回收引发的堆外 UAF（`P0-10`）；重构 `CRITICAL` 内存水位反压，消除持 `L3` 锁等待迁移的三向死锁并补齐 `notifyStateChanged` 唤醒接线（`P0-11`）；
  - **并发竞态与写批锁序**：修复 `PubSubBroker` 桶锁外读取 `size()` 竞态、`ShardWorker` 批写与 `KeyLock` 锁序/生命周期竞态（`P0-12`/`P0-13`/`P1-08`）；
  - **SSRF 防护与在线终端隔离**：`OutboundUrlGuard` 与 `K8sEndpointGuard` 补全 IPv6 `::ffff:0:0/96`（IPv4-mapped）、RFC 2765 `::ffff:0:0:0/96`（IPv4-translated）、`64:ff9b::/96`（NAT64）、`fd00:ec2::254/128`（AWS IPv6 IMDS）与 `fe80::/10` 拦截（`P0-17`）；控制台在线终端（`/api/v1/terminal/execute`）显式拒绝 `MULTI`/`EXEC`/`DISCARD`/`WATCH`/`UNWATCH` 等有状态事务命令，避免在共享连接池上跨用户污染连接状态（`P1-13`）；收紧 `P1-16` 认证与审计边界。
- **Fix Wave C — 部署配置、Helm/NetworkPolicy、Operator 安全与 Benchmark 门禁对齐（11 项，含 `P0-19`–`22`、提拔 `P1-26`/`27`/`28`/`30`/`31`/`33`、`P2-01` 与发版基准修正）**：
  - **Docker Compose HA+Prod 与 Nginx/Ingress 一致性**：`docker-compose.prod.yml` 通过 YAML Anchor + `profiles: ["ha"]` 同步覆盖 `console-server` 与 `console-server-2` 生产安全策略，兼顾单副本与 HA+Prod 部署（`P0-21`）；统一 `console-web/nginx.conf`、`deploy/console/nginx-ha.conf` 与 Helm Ingress 对 `/api/v1/stream/` 的无缓冲、禁 gzip、长超时与 CSP 配置（`P0-22`）；
  - **Helm RBAC 最小权限与 NetworkPolicy**：`console-server-rbac.yaml` 将 `tieringkvclusters` 权限最小化为 `["get", "list", "patch"]`；`networkpolicy.yaml` 在继续锁死回环与云元数据网段的同时放行内网 `:6443` / VPC K8s API 访问（`P1-27`/`P1-28`）；
  - **Kubernetes Operator 选主与 Pod 安全加固**：修复 `OperatorLeaderElector` 丢租后未立即中止协调循环的脑裂隐患，为 Operator 纳管 Pod 启用 `readOnlyRootFilesystem: true`、`automountServiceAccountToken: false`、`/tmp` `emptyDir` 与角色化 `resources` 限额（`P0-19`/`P0-20`/`P1-30`/`P1-31`），并修复 `KeyLock` 引用计数防解锁前移除竞态（`P1-26`）；
  - **发版基准门禁对齐**：将 `TieringBenchmarkTest.migrationThroughput` 切换至生产批量迁移 `submitBatch` 并补全 `MigrationScheduler.runBatchInternal` 的 `completionListener` 回调，确保 `release.yml` 全量 Benchmark 稳定 44s 通过。
- **HA 长跑烟测实测可观测性与 SSE 断连加固（2 项）**：
  - `ConsoleMetricsBinder` 为 `tieringkv_console_sse_connections_active` 与 `tieringkv_console_jwt_cache_size` 显式启用 `.strongReference(true)`，根治 Micrometer 默认弱引用在首次 Young GC 回收 lambda 后指标永久输出 `NaN` 的生产隐患；
  - `GlobalExceptionHandler` 新增 `AsyncRequestNotUsableException` / `AsyncRequestTimeoutException` 静默处理并在 `response.isCommitted()` 时跳过 JSON 错误写回，消除 SSE 客户端正常断连时的 `ERROR` 堆栈与二次 `HttpMessageNotWritableException` 告警。

## [6.5.0] - 2026-12-02

### Added

- **真正一致物理快照、WAL 连续归档与异地 S3 PITR 全栈闭环（Wave 4 K3-1 / K3-2 / K3-3，`ADR-0376` / `ADR-0377` / `ADR-0378`）**：
  - **K3-1 一致物理快照**：加固 `TierWorkerPool.awaitIdle` 在途任务追踪消除出队竞态窗口，打通热/冷层一致物理快照落盘与 `BGSAVE` / `LASTSAVE` 一致性语义；
  - **K3-2 WAL 连续归档与内核 PITR 引擎**：支持 WAL 分片归档、时间点重放引擎与 `@admin` ACL 隔离的 `WAL.ARCHIVE` / `PITR.INFO` 命令，精准重放类型化 KV（String/Hash/List/Set/ZSet/Stream/JSON/TimeSeries）与 Path A 向量（Path B 多集合向量保持在基线物理快照时间点）；
  - **K3-3 零新增依赖 S3 归档、离线 CLI 与控制台 PITR 向导**：新增纯 JDK 21 `HttpClient` + AWS SigV4 流式上传 `S3ArchiveStore`（锁定 `HTTP/1.1` 兼容 RustFS/MinIO/AWS S3，零改动 `pom.xml`）、`SnapshotArchiver`（先写数据对象后写 `snapshot-manifest.json` 哨兵，本地 `BGSAVE` 成功与异地归档失败完全隔离）、离线恢复工具 `PitrRestoreCli` / `scripts/pitr-restore.sh`（显式拒绝明文密钥命令行参数，强制环境变量注入）、Flyway `V14__pitr_recovery_plans.sql` 恢复计划表与控制台 PITR 恢复向导；
  - **真实 RustFS 异地容灾 E2E 冒烟**：在 `docker-compose-s3-e2e` 新增 `scripts/verify-s3-pitr-smoke.sh`，端到端验证「`BGSAVE` + WAL 连续归档入真实 RustFS → 彻底删除本地 `wal`/`cold`/`snapshots` → 离线 `pitr-restore.sh` 跨 `FLUSHALL` 完整恢复校验」（实测 11.4s 全通）。
- **Netty `io_uring` 原生网络传输层（Wave 4 K2-a，`ADR-0379`）**：
  - 根 `pom.xml` 引入 `io.netty:netty-bom:4.1.137.Final` 锁死全部 6 模块 Netty 家族版本，引入 `netty-incubator-transport-native-io_uring:0.0.26.Final`（`linux-x86_64` & `linux-aarch_64`，Trivy `0` CVE）；
  - 唯一配置入口 `-Dtieringkv.transport=auto|io_uring|epoll|nio`（不侵入 `application.yaml` 与存储引擎），默认保持保守 `auto`（`epoll -> nio`，永不隐式开启 `io_uring`），覆盖探测期（非 Linux / `seccomp` `EPERM`）与运行期（`RLIMIT_MEMLOCK` / JNI 异常）两阶段安全降级及单次结构化 `WARN` 去重；
  - `INFO server` 新增 `io_transport`、`io_transport_requested`、`io_transport_degraded`、`io_transport_fallback_reason` 字段，并更新 Helm `values.yaml` 运维前提注释；已在 Linux `x86_64` 实测 `IOUring.isAvailable=true -> active=io_uring`。
- **多 K8s 集群联邦管理（Wave 4 U2，`ADR-0380`）**：
  - 新增 Flyway `V15__k8s_federation_targets.sql`（`k8s_federation_target` 表），Bearer Token 采用 AES-256-GCM 静态加密存储；
  - 新增面向内网 K8s API Server 的 `K8sEndpointGuard`（强制 HTTPS，双阶段 DNS 解析防 DNS Rebinding，硬拦截回环、云元数据 `169.254.0.0/16` / `100.100.100.200` / `fe80::/10` 及 NAT64/6to4/Teredo/IPv4-mapped IPv6，同时默认放行 RFC1918 VPC 私网）与 `K8sTargetClientCache`（锁定 `Redirect.NEVER` 并修复存量 `HttpClient` 泄漏）；
  - 跨集群清单聚合采用有界线程池 4s 超时并发扇出与单集群故障隔离，落地方案 A（DB 非空即成为唯一权威源）及旧写路由多目标无 `default` 时 Fail-Closed 返回 `400`；严格 `ADMIN` RBAC 保护目标 CRUD 与连通性探测；前端拆分 `K8sFederationPanel.vue` + `K8sTargetDialog.vue`。
- **控制面 SSE 实时数据流（Wave 4 U1-b，`ADR-0375`）**：
  - 新增 `/api/v1/stream/dashboard` SSE 实时推送通道（支持 HA 备副本平滑追尾与断线配额自动回收），前端总览与看板接入流式实时刷新。
- **控制面 JWT 鉴权状态有界短缓存（Wave 4 S5，`ADR-0374`）**：
  - 纯 JDK 有界 5s TTL 缓存降低高频接口与 SSE 请求的 DB `sys_user` 鉴权查询开销，并在登出/改密/禁用/角色变更时立即失效本地条目，同步对齐 HA 跨副本吊销门禁。
- **高可用持久化告警状态与安全纵深加固（Wave 1 / 2A / 3A / 3C）**：
  - **Flyway `V13__alert_ha_state.sql`（Wave 2A）**：新增 `alert_eval_state` 表实现告警持续时长与 Webhook 静默状态的多副本原子持久化与故障转移无缝续接，隔离 `@Scheduled` 线程池并实现有界并行监控采集与跨副本资源协调；
  - **O(1) WAL `CLEAR_ALL` 屏障（Wave 3C K1）**：引入基于 epoch 的冷层对账机制，消除大键空间 `FLUSHALL` 阻塞；
  - **安全纵深加固（Wave 1 / 3A）**：新增 `OutboundUrlGuard`（Webhook SSRF IP Pinning 与宽网段告警）、Helm `NetworkPolicy`、CSP/MySQL TLS 配置、`console-web` 迁移至 Alpine 3.24 + 发行版 Nginx 1.30.8 非特权只读根文件系统容器，并新增常驻 4 镜像 Trivy 扫描（`container-image-scan`）与 Vitest/JaCoCo/SpotBugs 硬门禁。

### Changed

- **高管线写路径深度优化（Phase 1–3：Sharded WAL + 连续写批聚合 + 分块预分配/`fdatasync`/`O_DIRECT`，见 [docs/benchmark/v6.5.0-wal-write-path-report.md](docs/benchmark/v6.5.0-wal-write-path-report.md)）**：
  - **Phase 1（16 分片 Sharded WAL + 零分配直写 + `Checkpoint v2` 无锁低水位）**：新增 `WalShardRouter`（与 `ShardRouter` 同源 FNV-1a 路由）与 `WALShard`（每分片独占 64 KB 堆外暂存缓冲 `stageBuffer` 消除 `EVERY_SEC/NO` 无自旋 `parkNanos` 风暴与微批次 `pwrite64` 系统调用放大；`ALWAYS` 采用 64 次自旋 + 50 µs 短退避 Group Commit）；`WALRecord.encodeInto` + `ThreadLocal<CRC32C>` 实现写路径零堆分配；`CheckpointManager` 升级 `VERSION=2`（分片低水位向量 + 整文件尾部 CRC32C，兼容 v1），`ShardedRecoveryManager` 支持旧版单 WAL 自动无损迁移、16 线程并行恢复及 `wal.shards` 变更归并重分片；
  - **Phase 2（`ShardWorker` 连续写批聚合 + 全存储装饰链透传）**：新增 `BatchableShardTask` 与 `WriteOp`，`ShardWorker` 将 `drainTo(64)` 中的连续 `SET`/`DEL` 聚合成单次 `StorageEngine.applyWriteBatch`（256-bit 位图严格升序加锁无死锁，遇读/读改写命令立即刷出保线性一致，OOM 拒 `SET` 放行 `DEL`）；`VectorIndexSyncStorageEngine` 无向量时跳过前置全栈 `delegate.get(key)`；
  - **Phase 3（4 MB 分块预分配 + `fdatasync` + 纯 Java 21 `O_DIRECT` + 可观测性）**：`LogSegment` 移除 `BufferedOutputStream`，支持 4 MB 分块预分配、`force(false)`（`fdatasync`）与 Linux `ExtendedOpenOption.DIRECT` 4 KB 对齐尾页覆写（不支持挂载自动回退 NIO）；`WALReader` 识别预分配全零尾为干净逻辑 EOF；`config/application.yaml` 与 `TieringConfig` 新增 `wal.shards`/`io-mode`/`preallocate`/`batch-max-entries`；`deploy/console/docker-compose.yml` 拆出 `core-wal:/app/data/wal` 独立卷；`INFO persistence` 与 `/metrics` 暴露 `tieringkv_wal_*` 指标；
  - **同机容器实测收益**：`SET c=50, P=16`（`WAL EVERY_SEC`）由 `90,539 rps`（P50 `9.167 ms`）跃升至 **`376,648 rps`（4.16×，P50 降至 `1.039 ms` / -88.7%，达同窗无持久化 Redis 7 的 55.4%）**；强持久化 `WAL ALWAYS` 由 `6,154 rps` 跃升至 **`126,582 rps`（20.57×，P50 降 96.2%）**，开启 `O_DIRECT` 下 max 长尾收敛 `10.4×`（`208.3 ms → 20.1 ms`）；零分配写使 63 万键容器 RSS（`-Xmx2g` 默认 / ZGC 软上限调优）进一步降至 **`931.1 MiB`（-33.2%） / `641.7 MiB`（较 `v5.0.0` 降 53.4%）**；新增 `ShardedWalAndCheckpointV2Test` 与 `ShardWriteBatchingIntegrationTest` 全绿。
- **控制面 Precision Light 视觉体系重构与模块化治理（Wave 3B / `TD-094 v2`）**：
  - `console-web` 全面重塑为 Precision Light 统一浅色设计令牌体系（新增 `designTokens.test.ts` 守卫），按域拆分核心视图与 `BackupService` 职责，规范 SLF4J 结构化日志，修复多模型弹窗 Teleport DOM 隔离问题。

## [6.4.0] - 2026-11-27

### Added

- **备份完整性校验、Dry-Run 冲突预览与预恢复安全快照（D1）**：
  - Flyway `V12__backup_integrity_and_audit_trace.sql` 为 `backup_record` 新增 `sha256`/`verify_status`/`verified_at`/`pre_restore_backup_id`，为 `op_log` 新增 `request_id` 及索引 `idx_op_log_request_id`；
  - `BackupService` 导出期外包 `DigestOutputStream(SHA-256)` 零额外 I/O 落库精确摘要（Local + S3 双后端）；新增 `POST /api/v1/backups/{id}/verify`（全文件流式 SHA-256 + Gzip/JSONL 校验，单字节篡改即标记 `CORRUPTED`）、`POST /api/v1/backups/{id}/restore/preview`（100 键批量 RESP Pipeline `EXISTS` 只读冲突预检）及 `RestoreRequest(createSafetySnapshot)` 预恢复自动保护快照；
  - 前端 `BackupsView.vue` 新增完整性列、短 SHA-256 Tooltip、「校验」按钮与两步「安全恢复向导」。
- **键空间大键/前缀/TTL 诊断 + Prometheus 业务指标 + 全链路 Request-ID（D2）**：
  - 新增 `KeyspaceAnalyzerService` 与 `POST /api/v1/keys/analyze`（受限 `SCAN` + 100 键批量 Pipeline 探测 `TYPE`/`TTL` 及各类型尺寸，产出类型分布、TTL 健康度、Top 前缀聚合、Top-N BigKeys 与优化建议），前端 `KeyspaceView.vue` 新增「大键 / 前缀 / TTL 诊断」页签及 `keyspaceAnalyzer.ts` 单测（Vitest `38/38`）；
  - 新增零外部依赖 `ConsoleMetricsBinder` 与 `RespPoolHealthIndicator`，向 `/actuator/prometheus` 暴露被纳管实例指标（`tieringkv_instance_*`，支持实例注销防基数泄漏）、RESP 连接池水位/超时指标（`tieringkv_console_pool_*`）与告警/备份/恢复/审计计数指标；启用 Spring Boot 4 `/actuator/health/liveness` 与 `/actuator/health/readiness` 分离探针；
  - 新增 `RequestCorrelationFilter`（支持 `X-Request-Id` 透传与 W3C `traceparent` 提取），贯穿 SLF4J MDC、`X-Request-Id` 响应头（CORS 放行）与 `op_log.request_id`，`AuditController`/`AuditView.vue` 支持按 `Request ID` 精确检索、复制与 CSV 导出（控制面 `203` 项测试，JaCoCo LINE `80.74%`，OpenAPI `0` 漂移）。
- **标准 Helm v3 Chart、Grafana/Prometheus 观测包与 CycloneDX 1.5 SBOM（D3）**：
  - 新增 `deploy/helm/tiering-kv/` 全栈 Chart（支持 `standalone`/`cluster` 数据面 ZGC StatefulSet、多副本 HA `console-server` 自动切换 DB 登录限流与 PDB、`console-web` + Ingress、可选 Operator、`ServiceMonitor` & `PrometheusRule`），同步刷新 `deploy/kubernetes/tiering-kv/` 镜像标签；
  - 新增 `deploy/observability/` 观测资产包（10 面板 `grafana-dashboard.json`、10 条 `prometheus-alerts.yaml`、`README.md`）；
  - 升级 `scripts/sbom.sh` 支持零依赖 CycloneDX 1.5 JSON 输出（`--cdx`），CI 新增 `helm-and-observability-lint` 门禁，发布流水线同步随 Release 上传 `tiering-kv-sbom.cdx.json`。
- **第 9 组全栈 E2E 与 HA 观测指标门禁（D4）**：
  - 新增 `console-web/e2e/integrity-and-analyzer.spec.ts` 端到端验证备份完整性校验、Dry-Run 冲突预览与保护快照恢复、键空间 BigKey/前缀/TTL 诊断及审计 `Request ID` 追踪；
  - 扩充 `docker-compose-ha-smoke` 断言双副本 `liveness`/`readiness` 探针、`tieringkv_*` Prometheus 指标与 `X-Request-Id` 代理回写。

## [6.3.0] - 2026-11-26

### Changed

- **内核高性能专版（Path B：B1–B4 全栈内核优化，见 [docs/benchmark/v6.3.0-kernel-optimization-report.md](docs/benchmark/v6.3.0-kernel-optimization-report.md)）**：
  - **协议/网络/调度优化（B1）**：
    - `RespDecoder`（零拷贝 `readAsciiLong`、`ByteProcessor.FIND_CR`、无栈单例 `IncompleteInputException`）、`RespEncoder`（预编码静态帧与 `:0..1024` 整数表、`writeAsciiLong`）、`RespRequestParser`（热 ASCII 命令零分配驻留）与 `CommandEngine`（`isLowerAscii` 快路径 + `COMMAND_KEYS` 缓存）；
    - 引入 `netty-transport-native-epoll:4.1.137.Final`（`linux-x86_64` & `linux-aarch_64`，Trivy `0` CVE 例外），新增 `NettyTransportFactory` 自动 Linux Epoll / NIO 回退；`TieringKvServer` / `ConnectionInitializer` / `CommandHandler` 启用 `PooledByteBufAllocator.DEFAULT`、`FlushConsolidationHandler(256, true)`、`channelReadComplete` 批冲刷与 `ResponseSequencer` 256 槽环形缓冲；
    - `KeyShardExecutor` / `ShardWorker` / `ShardQueue` / `ConcurrencyMetrics` / `ShardRouter` 消除全局 `AtomicInteger active` 热点（每分片 `LongAdder` + 单写 `AtomicLong`、`drainTo(64)` 批消费、位掩码路由），彻底消除 `c=200` 并发吞吐倒挂（回环实测 `c=50 81.4k/84.8k → c=200 91.7k/92.2k rps`，`c=50, P=16` 达 `651k/681k rps`）。
  - **内存瘦身、24-bit 内联 Morris-LFU 与 Generational ZGC（B2）**：
    - 在 `KeyValueEntry` 对齐间隙内联 24-bit Morris-LFU 热度状态（0 新增字节，99%+ 热读零 `volatile` 写），新增 `SampledLfuPolicy` 作为默认策略（`cache.eviction-policy: sampled-lfu`），`TrackingStorageEngine` 跳过 `AccessEvent` 分配；优化 `SkipList`（动态 `currentMaxLevel`、复用 `updateBuffer`、`numberOfTrailingZeros`）与 `MemTable`（`putOwned` + 256-bit 位图去重抽样）；`deploy/Dockerfile` 与 Compose 默认启用 JDK 21 Generational ZGC；
    - 同机同 JVM A/B 实测：63 万键 × 64B 存活堆从 `504.0 MB` 降至 **`174.0 MB`（-65.5%）**，8 线程并发读吞吐提升 **`9.13×`**（`472k → 4.31M ops/s`）。
  - **WAL Group Commit、16 分片 S3-FIFO 与并发冷层（B3）**：
    - `WALManager` / `WALWriter` 实现锁外编码与 CRC32C + Leader-Follower Group Commit（16 线程 `fsync=ALWAYS` 实测 `avgBatch=12.31` writes/fsync，总耗时 `29 ms`，刷盘次数降 `91.9%`）；
    - `BlockCache` 升级自适应 16 分片 SOSP'23 S3-FIFO（2,000 扫描块冲击下热点块 `120/120` 100% 存活）；`ColdStorageEngine` 升级 `ReentrantReadWriteLock` + 并发 `readers`（8 线程冷读 `115k~136k ops/s`、命中率 `99.90%`）；`BloomFilter` 改为零除法 FastRange（`0.4150%` FPR、`165.2 ns/probe`）；`Block.findEntry` 原地零全量解码查找。
  - **HNSW 零装箱扁平图、SQ8 量化与可插拔 FMA/SIMD 核（B4）**：
    - `HnswIndex` 邻接表重构为扁平 `int[][]` + 预归一化单位向量 + 上层 1-NN 贪心下降 + `ThreadLocal<SearchWorkspace>`（代数标记 `visitedGen[]` + 原始小/大根堆）；
    - 新增 `VectorDistanceKernel`（4 路展开 `ScalarFmaKernel` + 运行时 `jdk.incubator.vector` 安全探测）与 `ScalarQuantizerSq8`（`QuantizationMode: NONE | SQ8 | SQ8_RERANK`），支持 `TKHN` v2 持久化并 100% 兼容 `TKHN` v1 反序列化；`VectorIndexStore` 新增 `rebuildIndex(QuantizationMode)`；
    - 实测：`HnswSearchBenchmarkTest`（20K×64D）`P50 0.473 ms → 0.133 ms`（`3.56×`）、`P99 0.847 ms → 0.322 ms`（`2.63×`）；`SQ8` 向量内存减少 `69.1% ~ 75%`，`SQ8_RERANK(ef64)` 2K×64D `Recall@10 = 0.9700`。

### Fixed

- **分布式快照测试与迁移池竞态稳健化**：提升 `RaftNodeSnapshotIntegrationTest` 同步 fsync 选举窗口与 leader 重试传播；`MigrationScheduler` 调整扩容判定时机并同步 `TierWorkerPool.adjust()`；修复稀疏表下 `MemTable.sampleLiveEntries()` 采样覆盖率边界。

## [6.2.0] - 2026-11-26

### Added

- **控制台多模型工作台（`/#/multimodel`，C1）**：
  - `RespCodec` 兼容 Tiering-KV RESP2 `RespDouble`（`:0.95\r\n`）及 RESP3 `,` 浮点 / `_` Null 帧；`Main.java` 为单机 `VectorCollectionRegistry` 接线 `configureCheckpoint(vectorDir)` 打通 `VECTOR.CHECKPOINT`；
  - 新增 `MultiModelService` 与 `MultiModelController`（`/api/v1/multimodel/**`），基于内核既有 26 条多模型命令提供 Vector HNSW（集合管理/Top-K 检索/落盘）、TimeSeries（键发现/写入/范围查询与 7 种桶聚合/`REDUCE`）与 JSON Path Explorer（键发现/路径查询/原地编辑/数值自增/数组追加），写操作受 RBAC 与审计保护，普通 Redis 优雅返回 `supported=false`；
  - 新增前端 `MultiModelView.vue`、`multimodel.ts`/`multimodel.test.ts`（Vitest 36/36）。
- **分布式集群拓扑与 K8s Operator 零依赖桥接（`/#/topology`，C2）**：
  - 新增 `ClusterTopologyService`（`/api/v1/cluster/topology`），解析 `# Cluster` / `# Transaction` / `# Persistence` 并按 `CRC16 % N` 精确计算 16384 HashSlot 分布；
  - 新增零外部依赖 `K8sOperatorBridgeService`（纯 JDK 21 `HttpClient` + Jackson 3，`/api/v1/cluster/k8s/**`），直连 `tieringkv.io/v1/tieringkvclusters` 实现 CR 列举、在线扩缩容、滚动升级镜像与注解触发按需备份 Job，未接入 K8s 时优雅降级；
  - 新增前端 `TopologyView.vue`（ECharts 6 16384 槽位分布图 + Region 清单 + 2PC 事务面板 + K8s CR 操作面板）；同步更新 `docs/api/openapi.json` 与 `console-web/src/api/schema.d.ts`（0 漂移）。
- **第 8 组全栈 Playwright E2E 门禁（C3）**：
  - 新增 `console-web/e2e/multimodel-and-topology.spec.ts`，实测覆盖 Vector HNSW / TimeSeries / JSONPath 及 `/#/topology` 端到端闭环。

### Fixed

- **多副本控制面冷启动 Flyway 竞态加固**：新增 `FlywayConfig` 与 `FlywayConfigTest`，以 MySQL 会话级咨询锁 `GET_LOCK('tiering_console_flyway_migrate', 60)` 串行化多副本首次建表与迁移（H2 透传），根治双副本并发冷启动时的 `flyway_schema_history already exists, and is empty` 异常。

## [6.1.0] - 2026-11-26

### Added

- **分布式 Gateway 全量运维命令与 Participant 物理快照（A1）**：
  - `RpcMessageType` 向后追加 `TXN_SCAN(36)` / `TXN_SCAN_RESPONSE(37)` / `TXN_CHECKPOINT(38)` / `TXN_CHECKPOINT_RESPONSE(39)`（原 `1..35` 线协议零改动），贯通 `TxnParticipantClient` → `RegionTxnClient` → `TxnParticipantRpcHandler` → `TransactionParticipant`；
  - `ParticipantRuntime` 实现 `TKVS` v1 原子二进制快照落盘（`FileDescriptor.sync()` + 临时文件原子替换 `region-<id>-checkpoint.snap`）与启动自动恢复；
  - `CoordinatorStorageEngine` 实现跨 Region 归并 `iterator()`（`SCAN`/`KEYS`）、聚合活跃键 `size()`（`DBSIZE`/`# Keyspace`）与强失败感知 `checkpointAll()`；`GatewayRuntime` 接线 `SlowLog`、`PhysicalSnapshotCoordinator`（`BGSAVE`/`LASTSAVE`/`# Persistence`）与 `INFO` `# Cluster` / `# Transaction` 段落；`CoordinatorRuntime` 修复同主机多端口 Peer 路由键冲突；
  - 新增 `GatewayRuntimeOpsTest`（真 TCP 2 Region 端到端与重启恢复测试），并升级 `scripts/kind-operator-e2e.sh` Stage 5 硬断言真实分布式 `dbsize=:[1-9][0-9]*` 与 `bgsave=+Background saving started`。
- **控制台定时备份策略与 JWT `token_version` 实时吊销（A2）**：
  - 新增 Flyway `V11__backup_schedules_and_token_revocation.sql`（`sys_user.token_version` + `backup_schedule` 表）；
  - `JwtService` 与 `JwtAuthenticationFilter` 接入令牌版本号实时核验，新增 `POST /api/v1/auth/logout`，并在登出、自助改密、管理员重置密码、禁用账号与变更角色时自动递增 `token_version` 实现跨副本即时失效；
  - 新增 `/api/v1/backups/schedules` CRUD 与 `POST /{id}/run-now`（支持 5 段 Unix / 6 段 Spring Cron 与 `LOGICAL`/`CHECKPOINT` 双模式）、`DbLeaseLockService`（`scheduler:backup-schedule`）单活调度与 `BackupRetentionService.purgeInstance` 留存清理；
  - 前端 `auth.logoutAndRevoke()` 联动登出吊销与改密后会话清理，`BackupsView.vue` 新增「定时备份策略」管理面板；同步更新 `docs/api/openapi.json` 与 `console-web/src/api/schema.d.ts`（0 漂移）；新增 `TokenRevocationApiTest` 与 `BackupScheduleServiceTest`（控制面共 182 项测试，JaCoCo 行覆盖率 `80.39%`）。
- **全栈 E2E 与 HA 跨副本吊销门禁（A3）**：
  - 新增 Playwright 规范 `console-web/e2e/backup-schedules-and-revocation.spec.ts`（定时备份策略生命周期 + 登出/改密旧令牌立即 `401`）；
  - `.github/workflows/test.yml` 的 `docker-compose-ha-smoke` 增设跨副本 JWT 实时吊销断言（一副本登出，双副本均立即返回 `401`）。

## [6.0.0] - 2026-11-26

### Changed

- **控制面底座现代化：Spring Boot 4.2 + Spring Framework 7 + Jackson 3（B1）**：
  - `console-server` 升级至 `spring-boot-starter-parent:4.2.0`（Spring Framework `7.1.0`、Spring Security `7.2.0`、Tomcat `11.0.27`、Hibernate `7.4.15.Final`、Flyway `12.11.0`、Logback `1.6.6`、Jackson `3.1.8`）与 `springdoc-openapi-starter-webmvc-ui:3.2.1`，接入 Spring Boot 4 模块化 starter（`spring-boot-starter-flyway`、`spring-boot-starter-webmvc-test`、`spring-boot-starter-security-test`）并移除旧 Spring Boot 3.5 CVE 临时版本覆盖；
  - `JacksonConfig` 迁移至 `JsonMapperBuilderCustomizer` + `tools.jackson.databind.*` + `DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS`，严格保持 `yyyy-MM-dd HH:mm:ss` 与 `non_null` 输出契约；`SecurityConfig`、`AlertWebhookDispatcher`、`BackupService` 与 20 个控制面测试同步迁移至 Jackson 3 及 `org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc`，新增 `Jackson3AndJwtCompatTest`（控制面共 175 项测试，JaCoCo 行覆盖率 `79.77%`，OpenAPI 契约 `0` 漂移）；
  - `JwtService` 升级 `jjwt:0.13.0` 并以原生 Jackson 3 `JsonMapper` 实现 `Serializer`/`Deserializer`，彻底移除 `jjwt-jackson`，产物 `BOOT-INF/lib` 实现 **0 个 Jackson 2 `jackson-databind` 残留**；`application.yml` 更新 `UserDetailsServiceAutoConfiguration` 至 Boot 4 新包路径。
- **零 Trivy 例外清零（TD-085 正式关闭）与前端全零漏洞升级（B2）**：
  - 清空 `.trivyignore`（移除原 `spring-webmvc 6.2.19` 的 `CVE-2026-47884` 与 `CVE-2026-47890`，有效例外条数归 **`0`**）；
  - 在 `.github/workflows/test.yml` 新增常驻 **`security-scan`** 门禁（断言 `.trivyignore` 0 有效条目并运行 Trivy `CRITICAL,HIGH` 全仓与 JAR 扫描）及 `npm audit --audit-level=high` 校验；
  - `console-web` 升级 `echarts@^6.1.0`、`vue-tsc@^3.3.14`、`mermaid@^12.3.0`、`typescript@~5.9.3`（并适配 `AlertsView.vue` `channelForm` ref），实现 **`npm audit` 全级别 `0 vulnerabilities`**（critical/high/moderate/low 全归零），Vite 构建 0 超限告警（`echarts` 块 `537.62 kB < 600 kB`）、Vitest `32/32` 与全量 Playwright E2E 全绿。

### Fixed

- **CI 洁净度归零**：移除 `.github/workflows/transaction-e2e.yml` 中 `operator-kind-e2e` 未使用的宿主机 `setup-java` Maven 缓存，消除 `Path Validation Error` 警告标注，全量工作流（`build` / `test` / `transaction-e2e` / `benchmark` / `release`）均达到 `attempt=1` 零注解通过；`scripts/kind-operator-e2e.sh` 镜像替换正则版本无关化。

## [5.4.0] - 2026-11-25

### Added

- **Kubernetes Operator 真实集群实战闭环（A1–A3）**：
  - **核心修复与全生命周期协调（A1）**：
    - 修正 `tiering-operator/pom.xml` `<mainClass>` 为 `io.tieringkv.operator.k8s.TieringKVOperator`，修复 `K8sTieringKVCluster` 缺失 `@Kind("TieringKVCluster")` 与 `Namespaced` 标记接口的问题；
    - 升级 `deploy/operator/tieringkvcluster-crd.yaml`：声明 `subresources.status: {}`、`additionalPrinterColumns`（`Phase / Meta / Storage / Gateway / Image / Age`）、可选规格字段（`gatewayReplicas`、`storageClassName`、`metadataStorageSize`、`storageDataSize`）与完整备份状态字段（`phase`、`lastBackupJob`、`lastBackupStatus`、`lastBackupTime`、`message`）；
    - 加固 `K8sActionApplier`：修正存储层 Pod 角色为 `ROLE=participant`（`start.sh` 同时兼容 `participant|storage`）；`StatefulSet` / `Service` 已存在时采用不可变字段安全 `edit()` Patch（不覆盖 `volumeClaimTemplates` 与已分配 `clusterIP`）；三层工作负载接入 TCP `readinessProbe` / `livenessProbe` 与 `tieringkv.io/config-hash` 配置滚动哈希；备份 `CronJob` 改为真实 RESP（`PING` + `DBSIZE` + `BGSAVE`）且 `suspend: false`，新增 CR 注解 `tieringkv.io/backup-request-id` 按需触发 `batch/v1 Job` 并回写状态；`deleteCluster()` 改为按名称逐个以 `DeletionPropagation.BACKGROUND` 清理备份 Job（无需 `deletecollection` 权限）且严格保留全部 PVC。
  - **Operator 生产运行态加固（A2）**：
    - 新增零外部依赖健康探针服务 `OperatorHealthServer`（`:8088`，`/healthz` 存活 + `/readyz` 动态跟随 Watch 与选主状态）；
    - 新增基于 `coordination.k8s.io/v1 Lease` 的 `OperatorLeaderElector`（抢占、周期续租、超时接管、优雅停机释放）；
    - 加固 `Fabric8OperatorClient`（已有资源走命名空间级 `replace()`、`resourceVersion` 同步与状态回写 `409` 自动重拉重试）与 `TieringKVOperator`（每 CR `ReentrantLock` 串行互斥、`WATCH_NAMESPACE` 隔离、`SIGTERM` 优雅停机）；
    - 新增最小权限 `deploy/operator/rbac.yaml`（明确禁止 `persistentvolumeclaims` 删除权限）、生产清单 `deploy/operator/deployment.yaml`（UID `10001:10001` 非 root 只读安全上下文）与 `deploy/operator/kind-cluster-sample.yaml`，补齐 `deploy/Dockerfile.operator` 健康检查与非 root 权限；新增 `K8sActionApplierLifecycleTest` 与 `OperatorRuntimeTest`（Operator 模块共 78 项单测全绿）。
  - **真实 `kind` 集群 6 阶段全生命周期 E2E 与 4 镜像发布（A3）**：
    - `K8sActionApplier.ready(...)` 增加滚动升级中 `updatedReplicas` 感知；
    - 新增 `scripts/kind-operator-e2e.sh` 并在 `.github/workflows/transaction-e2e.yml` 新增 `operator-kind-e2e` 真实 K8s 门禁：实测覆盖 Operator 就绪与 Lease 选主 → 创建 CR（1/2/1）+ RESP 读写 → 在线扩容 `storageReplicas 2→3` + `regions.conf` 自动补全 `r3` → 镜像滚动升级 `e2e-v1→e2e-v2` + RESP 读写 → 注解触发按需备份 Job `SUCCEEDED` 状态回写 → Finalizer 删除 CR 清理工作负载并 100% 保留 4 块 PVC；
    - `.github/workflows/release.yml` 扩展为 4 镜像 GHCR 发布（新增 `ghcr.io/holylaw7/tiering-kv-operator:<tag>`）并附带 `checksums.sha256` Release 资产。

### Fixed

- **GitHub Actions 稳定性与零告警加固**：所有 5 个工作流接入 `.github/maven-ci-settings.xml`（Google Cloud Maven Central 镜像）与 Maven 3.9 `429/5xx` 重试参数消除构建限流抖动，升级 Actions 至原生 Node 24（`setup-node@v6` / `upload-artifact@v6` / `action-gh-release@v3`），修复 `MultiKeyCommandTest` varargs 编译器告警，实现全量工作流 `attempt=1` 零注解通过。

## [5.3.0] - 2026-11-25

### Added

- **S3 / RustFS 真实对象存储端到端验证与 CI 门禁（M2）**：
  - 加固 `S3BackupStorageBackend`：新增有界超时（连接 5s / 读写 30s / 单次 API 调用 60s，可通过 `console.backup.s3.*-timeout-ms` 配置）、统一 `IOException` 包装与凭据脱敏、`NoSuchBucketException` 判别及失败后可重试恢复；
  - 新增 Playwright 专项规范 `console-web/e2e/backups-s3-storage.spec.ts`（覆盖 `s3://tiering-backups` 自动建桶、204 键 5 类型数据备份导出、流式 `.jsonl.gz` 下载解压校验、删键后 UI 异步恢复、留存清理与删除后 `404` 校验）；
  - 在 `.github/workflows/test.yml` 新增 `docker-compose-s3-e2e` 真实容器作业。
- **控制面多副本无状态化与双副本高可用（M3，零新外部中间件）**：
  - 新增 Flyway `V10__multi_replica_coordination.sql`（`console_lease` 分布式租约表 + `login_attempt` 多副本共享登录限流窗口表）；
  - 新增 `DbLeaseLockService`（`PROPAGATION_REQUIRES_NEW` 条件更新 + 主键冲突回退 + 同副本原地续租 + 宕机自动接管），接入 `BackupService` 跨副本同实例 `409` 互斥锁以及 `MonitorService`（2× 间隔防抖续租）、`BackupRetentionService`、`RetentionService` 定时任务单主选主；
  - 新增 `DbLoginAttemptStore`（`console.security.login-attempt-store=db`，生产与 HA Compose 默认启用），并加固 `BootstrapDataInitializer` 并发冷启动唯一约束容错；
  - 新增 `deploy/console/docker-compose.ha.yml` 与 `deploy/console/nginx-ha.conf` 双副本高可用部署覆盖，并在 `.github/workflows/test.yml` 新增实时双副本故障转移门禁 `docker-compose-ha-smoke`。
- **内核高阶可观测段落全景透出（M4）**：
  - `SystemInfoView` 向后兼容增量新增 `sections` 字段，`SystemInfoService` 透出 `INFO` 全部非空段落（覆盖 `Tiering / Persistence / Cluster / Replication / Txn / MVCC / Vector / MultiModel / Backup / Tracing` 等扩展段及标准段），并对 `sections` 与 `config` 中的口令/密钥/令牌类敏感字段统一脱敏为 `******`（不误伤 `total_keys` / `tiering_hot_keys` 等指标键）；
  - 同步更新 `docs/api/openapi.json` 与 `console-web/src/api/schema.d.ts`（0 漂移）；
  - `SystemView.vue` 新增「内核扩展段落（INFO Sections）」分栏浏览面板（支持段落切换、「仅扩展段落」筛选、实时检索、命中计数徽标及单段一键复制 KV 文本 / JSON），补齐 `SystemInfoServiceSectionsTest`、`infoSections.test.ts` 与 Playwright E2E 覆盖。

## [5.2.0] - 2026-11-25

### Added

- **控制面备份恢复异步化与权限加固（O1）**：
  - `GET /api/v1/backups/{id}/download` 收紧至 `ADMIN + OPS` 角色访问（`VIEWER` 返回 `403`）；
  - `POST /api/v1/backups/{id}/restore` 全面异步化至 `backupExecutor` 线程池，新增 Flyway `V7__backup_progress_tracking.sql`（`processed_keys`）与按 500 键 / 1 秒节流落库进度；前端备份页展示实时进度条并自动恢复轮询。
- **RESP 批量 Pipeline 与 TLS 加密连接（O2）**：
  - `RespClient` 与 `RespGateway` 新增 `executeBatch` 批量管线执行与 `TlsOptions`（TLS/SNI 与自定义 CA PEM 校验），新增 Flyway `V8__instance_tls_support.sql` 及实例表单 TLS 动态配置；
  - `KeyspaceService` 与 `BackupService` 接入 100 键批量 Pipeline，10,000 键全库导出耗时 `0.76s`、异步恢复后台耗时 `0.607s`、`/keys/scan` P50 `16.9ms`。
- **生产安全加固、告警 Webhook 渠道与容器健康检查（O3）**：
  - 收紧 `/actuator/info`、`/actuator/metrics/**`、`/actuator/prometheus` 至 `ADMIN` 角色；`ProductionConfigGuard` 增加静态加密主密钥校验与 `console.security.require-encryption-in-prod` 严格开关；
  - 新增 `LoginAttemptStore` 与 `ClientIpResolver`，支持用户名 + IP 双维度登录限流及受信代理 CIDR 解析；
  - 新增 Flyway `V9__alert_webhook_channels.sql` 与 `AlertWebhookDispatcher`（HMAC-SHA256 签名、静默窗口、3s 超时与 5xx 重试），前端告警中心新增“通知渠道”管理与测试发送页签；
  - 补齐 `deploy/console/docker-compose.yml` 全服务 `healthcheck`，新增 `docker-compose.prod.yml` 与 `.env.example`。
- **CI 门禁与测试体系扩容（O5）**：
  - `console-server` 接入 SpotBugs High（0 缺陷）与 JaCoCo 行覆盖率 ≥ 75% 门禁（当前 76.67%），同步纳入 `.github/workflows/test.yml`（含 `docker-compose.prod.yml` 校验）；
  - 新增前端 Store 单测（`auth.test.ts`、`instance.test.ts`，Vitest 共 29 项）与 3 组 Playwright E2E 规范（`backups-async-restore.spec.ts`、`alerts-webhook.spec.ts`、`instances-slowlog-audit.spec.ts`，全栈共 5 组 6 项全绿）。

### Changed

- **Web 前端按需瘦身与组件重构（O4）**：
  - 引入 `unplugin-auto-import` 与 `unplugin-vue-components` 按需解析 Element Plus，彻底消除 1,174.72 kB 全量 `element` 巨块，首包 CSS 由 372.86 kB 降至 62.23 kB（-83.3%），`chunkSizeWarningLimit` 收紧至 600 kB 且零告警；
  - 新增防重入轮询 Composable `usePolling.ts`（支持后台标签页自动暂停与可见刷新）与 `ResizeObserver` 防抖监听工具；
  - 将 1,383 行的 `DashboardView.vue` 模块化拆分为 191 行主容器与 4 个内聚子组件（`InstanceSummaryStrip` / `TieringMemoryPanel` / `TrendChartsGrid` / `SstableInventoryDrawer`）。
- **仓库卫生收敛（O5）**：移除 `console-web/scripts/` 下 27 个未被引用的历史临时调试探针脚本，保留全部文档引用及活跃验证脚本。

## [5.1.0] - 2026-10-28

### Fixed

- **冷层数据读不回来（TD-086，ADR-0361）**：迁移只写冷层、主读链从不查询冷层，
  导致超配后 60 万键仅 51.92% 可读回、`DBSIZE` 只统计热层。
  修复：`ColdStorageEngine` 新增 `entry()`/`liveCount()`；新增
  `TieringReadStorageEngine`（读回退、双删防复活、size 汇总、归并迭代器）；
  原子写 copy-up（INCR/APPEND/GETSET/GETDEL/UPDATE 保留 TTL）；
  `DBSIZE`/`SCAN`/`FLUSHALL` 覆盖冷层。复测 **命中率 100%**、`DBSIZE` 精确、
  冷读 P50 0.100ms（热读 0.099ms）。
- 新增 20 个测试（冷层条目 5 / 读装饰器 7 / 原子回填 8）。

### Added

- 容量模型（TD-084）：`scripts/capacity-probe.mjs` 实测边际每键开销
  ≈ **值大小 + 74 B**，1GB 可容纳约 614 万（100B）/ 98 万（1KB）/ 10.4 万（10KB）键。
- 端到端验证脚本 `scripts/verify-tiering.mjs`（确定性键名、命中率、冷热分段延迟）。

## [5.0.3] - 2026-10-24

### Fixed

- **依赖安全升级**：`netty` 4.1.136.Final → **4.1.137.Final**（修复 CRITICAL
  CVE-2026-75595 SNI 路由绕过）、`jackson` 2.18.9 → **2.18.11**（修复
  jackson-databind 多个 HIGH/MEDIUM）。由发布门禁的 Trivy 扫描发现。
- **控制面升级 Spring Boot 3.3.5 → 3.5.16**：3.3.5 的传递依赖在 2026 版
  漏洞库下有 67 项（9 CRITICAL / 24 HIGH，含 Spring Framework、Tomcat、
  Hibernate 等），升级后 spring-core 6.2.19 / jackson 2.21.4 /
  tomcat 10.1.55 / logback 1.5.34（产物 `BOOT-INF/lib` 已确认），
  控制面 45 用例全绿。门禁继续要求 tomcat ≥10.1.58（CVE-2026-65182，镜像源
  缺 10.1.58 故取 10.1.61）与 jackson ≥2.21.7。
- **已知例外**：`spring-webmvc` 6.2.19 的 CRITICAL CVE-2026-47884 仅在
  Spring Framework 7 修复（需 Spring Boot 4 + Jackson 3 迁移），
  记入 TD-085 与仓库根 `.trivyignore`（含暴露面评估）。
- **发布门禁漏洞等级收敛**：Trivy 只拦 **CRITICAL/HIGH**（MEDIUM/LOW 保留在
  CI 日志中作为报告），避免开发期 npm 依赖噪声阻塞发版；策略写入 ADR-0360。
- `quality-gates.ps1` / `dev-up.ps1` 在本机直连 Maven Central 返回 403 时
  自动使用仓库内镜像配置（`console-server/maven-settings.xml`）。

### Changed

- **发布链路自动化（ADR-0360）**：`release.yml` 标签触发从逐版本硬编码改为
  `tags: ["v*"]`，任意 v* 标签都会自动执行 三分片测试 → Benchmark →
  Trivy → GHCR 镜像 → Release（checkpoint-*/phase-* 不匹配）。
- 发布门禁新增 **console 作业**：控制面 `mvn test` + 前端
  `npm ci && npm run build`，避免"内核绿、前后端破"的发布。
- `scripts/release-notes.sh` 支持 v5/v6：优先读
  `docs/release/v<version>-release-notes.md`，缺失时从 CHANGELOG 抽取，
  新增版本不再需要往脚本追加分支。

## [5.0.2] - 2026-10-24

### Changed

- **版本号对齐**：`pom.xml` 的 `revision` 与 `console-server/pom.xml` 统一为
  `5.0.2`，`ServerVersion.SOURCE_VERSION` 同步；此前 tag 已到 v5.x 而
  pom 仍停留在 `4.1.0`，导致发布物名与版本号不一致。
- 构建脚本不再写死构件名：`scripts/dev-up.ps1` 从 `target` 中按修改时间
  挑选 `tiering-kv-*-shaded.jar` 与 `tiering-kv-console-*.jar`，后续
  版本升级无需再改脚本。
- `scripts/version-check.sh` 改为按当前版本动态定位发布说明
  （`docs/release/v<version>-release-notes.md`），不再硬编码历史文件。

## [5.0.1] - 2026-10-24

### Fixed

- **内存超限导致进程假活（TD-083，ADR-0359）**：对比实测发现，JVM 堆
  先于引擎计量触顶时会 `OutOfMemoryError`，事件循环线程死亡、连接被重置，
  但进程仍显示存活。修复包含三层防护：
  - `MemoryManager` 超限判定纳入真实堆占用（`-Xmx` × 0.9，可配），
    判定前做限频 GC 以避免"删完数据仍拒绝写入"的自锁；
  - `CommandEngine` 在压力下拒绝分配型写命令并返回
    `OOM command not allowed when used memory > 'maxmemory'.`，
    释放型命令（DEL/FLUSHALL/EXPIRE…）放行，读命令不受影响；
  - `CommandHandler` 捕获 `OutOfMemoryError` 并关闭连接，避免事件
    循环线程静默死亡。
- 复测：原 OOM 场景下改为稳定返回错误码，`PING` 正常、`FLUSHALL` 后可
  继续写入，日志无 OOM/重置（见 docs/benchmark/tiering-vs-redis7.md §4.2）。

### Verification

- 新增测试：`CommandEngineMemoryGuardTest`(5)、`WriteCommandsTest`(6)、
  `MemoryManagerHeapLimitTest`(5)。

## [5.0.0] - 2026-10-24

### Added

- **Web 运维管理平台（前后端分离）**：新增 `console-server`
  （Spring Boot 3.3 / JDK 21 / MySQL 8 / Flyway）与 `console-web`
  （Vue 3 + TypeScript + Element Plus + ECharts）两个模块，提供
  JWT + RBAC 认证、实例纳管与探测、5 秒指标采集与趋势看板、SCAN
  键空间浏览（按类型展开值、TTL 编辑）、在线终端（危险命令拦截）、
  告警规则与事件闭环、逻辑备份/下载/回放恢复、操作审计与保留策略、
  登录失败限流。
- INFO 补齐 Redis 兼容标准 section（server/clients/memory/stats/
  keyspace，ADR-0355），控制台按标准口径解析运行态，不再自行估算。
- 容器化交付：`deploy/console/docker-compose.yml`（内核 + 控制面 +
  前端 + MySQL + Nginx 同源反代），构建期使用阿里云 Maven 镜像与
  BuildKit 依赖缓存。
- 交付脚本：`scripts/env.ps1`（JDK 21 固化）、`dev-up.ps1` /
  `dev-down.ps1`、`quality-gates.ps1`、`api-smoke.mjs`、
  `api-bench.mjs`、`demo-load.mjs`。
- 文档：ADR-0356/0357/0358、`docs/design/console-platform-architecture.md`、
  `docs/design/console-data-model.md`、`docs/api/console-rest-api.md`、
  `docs/testing/console-test-report.md`。

### Fixed

- 服务端未复用调用方传入的 `MetricsRegistry`，INFO 读取的指标实例与
  实际埋点实例不同，导致 qps / 连接数恒为 0（TD-082）。

### Changed

- 控制面库表由 Flyway 独占管理（`ddl-auto: none`），Hibernate 不再做
  DDL 与类型校验；首次启动自动创建 admin 账号。
- 采集状态回写节流（最多 60 秒一次），避免 5 秒采集周期变成写库风暴。

### Verification

- 内核全量回归：`Tests run: 14958, Failures: 0, Errors: 0, Skipped: 13`
  （7 分 35 秒，JDK 21）。
- 控制面 `45` 个用例（H2 + MockMvc）全绿；接口端到端 `25` 项断言，
  本地栈与容器化部署各验证一遍。
- 接口延迟（并发 8）：overview P95 25.49 ms、trends P95 10.13 ms、
  instances P95 8.85 ms，目标 P95 < 200 ms。
- 内核吞吐：`demo-load.mjs` 6 连接 70 秒 471.8 万次请求，约 6.7 万 ops/s。

## [Unreleased]

### Added

- **G0-5B-3 Tracing 有界缓冲与聚合缓存（F2，ADR-0372）**：`TraceExporter` 从无界
  `CopyOnWriteArrayList` 改为容量 1024 的环形缓冲（可配置），满载淘汰最旧并累计
  `dropped`；总量/均值/最大值改为增量累加，`snapshot()` 为 O(1)；`TracingMetricsRegistry`
  不再遍历 Span，新增 `tracing_spans_total`/`tracing_dropped`/`tracing_capacity`。
  新增 9 例测试（含 1 万次写入后容量 64 保持不超限、并发读写下 total/dropped 一致）。
  内核全量回归 **15,143 例 0 失败 13 跳过**。`tracing_spans` 语义由"累计数"变为"保留数"，
  已在 ADR-0372 记录并保留 total 字段。
- **G0-5B-2 Gauge 刷新与写路径解耦（F3，ADR-0371）**：`onWriteCompleted()` 只更新
  3 个内存原子值，不再 `tablesSnapshot()` 与按表求和；新增独立 `StorageGaugeRefresher`
  （单线程、500ms、CAS 防重入、失败保留旧快照、幂等关闭）；`StorageMetrics` 增加不可变
  `ColdSnapshot` 整份发布，INFO 一次读取不会读到半新半旧；`Main` 中 INFO 的刷新钩子改为
  `null`（不触发、不等待）。新增 8 例测试（含 1000 次写路径调用后 tablesSnapshot 计数为 0）。
  内核全量回归 **15,134 例 0 失败 13 跳过**。未做吞吐/P99 前后对照。
- **G0-5B-1 冷层计数快照化（F1，ADR-0370）**：`ColdStorageEngine.liveCount()` 改为读
  `volatile` 快照，INFO/DBSIZE 不再在请求线程触发冷层全量扫描；写入只置脏，由
  1 秒周期的守护线程重算并原子发布（单线程、失败保留旧快照），构造时同步算一次。
  新增 `ColdLiveCountTest` 9 例（增删改、tombstone、TTL、flush、compaction、重启、
  并发、INFO 读快照语义），两处旧测试补 `refreshLiveCount()`（断言数值未改）。
  内核全量回归 **15,126 例 0 失败（13 跳过）**。未做 10 万冷键的 INFO 延迟对照，
  启动扫描与约 1 秒陈旧窗口作为明确语义保留。
- **G0-5A INFO 指标代码路径审计**：新增 本地 INFO 指标审计记录（未入库），
  逐段追踪 `INFO` 调用链（CommandRegistry → InfoCommand → ServerInfoProvider.render →
  各 section → ObservabilityRegistry），静态统计 **84 个字段**（O(1) 71、O(n) 10、IO/阻塞 3–4），
  确认 4 组 NEEDS_FIX：INFO 触发冷层全量扫描（cold.liveCount）、tracing 无界遍历、
  写路径每命令 O(表数) 刷新 gauge、每命令加锁与每 INFO 直方图分配；本阶段未改任何代码。
- **G0-4B 双实例容量竞争验证**：两个控制面进程（8080/8081）、两个独立数据目录的内核
  （6379/6383）、同一 MySQL 8.0.39 与同一备份路径；容量收紧到可用 150 MB、单次估算 100 MB。
  实测 A 导出 200 并预留 100 MB，B 并发导出 **507**，消息显示「已预留 100 MB」；
  A 完成（60,000 键 / 34,188,890 B）后预留 RELEASED，B 重试 **200**；6 条预留全部 RELEASED，
  无负数、无重复释放。G0-4 的两项缺口（真实 ENOSPC、跨实例协调）均已补齐。
- **G0-4A 真实 ENOSPC 验证**：在 WSL2 + tmpfs 2 MB 受限文件系统上运行同一 fat jar
  （控制面在 WSL，数据源为 Windows MySQL 8.0.39 跨边界），导出触发**真实 ENOSPC**：
  记录 FAILED「No space left on device」、临时文件清理干净、预留 RELEASED（used=0）；
  扩容到 64 MB 后重试 SUCCESS（3,716,478 B）。G0-4B 双实例竞争未完成：
  内核端口来自配置文件、6379 被残留进程占用、db_instance 对 (host,port) 唯一，
  无法在单机登记第二个可达实例，已如实记录为待补。
- **G0-4 备份容量保护与预留（ADR-0369）**：新增 `BackupCapacityService`——
  导出前按"文件系统可用空间 − 已预留 − 最小保留余量"判定，不足直接 **507**；
  预留写入 `backup_reservation`，用 `backup_capacity` 行级悲观锁串行化同存储路径判定；
  导出改为临时文件 + `ATOMIC_MOVE` 发布，失败清理临时文件并标记 FAILED；
  新增 `GET /backups/capacity`；V5 迁移建两张表。7 例单测 + 真实 MySQL 验证
  （正常导出预留→释放、无 .tmp 残留、空间不足 507 且发生在导出前）。
  未验证：真实 ENOSPC、双实例容量竞争 E2E、预留超时实际触发。
- **G0-3 生产配置安全启动门禁（ADR-0368）**：新增 `ProductionConfigGuard`（仅 prod/production），
  在 bean 初始化阶段校验并按 FATAL/WARN/INFO 分级：JWT 密钥（缺失/空白/默认值/<32 字节/
  低多样性/示例占位）、数据库口令（空/示例弱口令）、初始管理员口令（未配置/admin123/<12 位）
  为 FATAL；root 账户与本机 URL 为 WARN。日志只输出配置项名称与原因。新增
  `console.bootstrap.admin-password/username`，首次初始化管理员口令改由配置提供且不再打印。
  8 例单测 + 四个真实启动场景：prod 缺密钥/默认密钥均 EXIT=1，prod 合法配置启动且
  health 200，dev 默认配置不受影响；日志字符串检索未发现任何密钥或口令。
- **G0-2 备份保留策略与安全删除（ADR-0367）**：新增 `BackupRetentionService`——
  按实例保留最近 N 个成功备份（实例可覆盖，默认 10），永远保留最近一个可恢复点，
  FAILED 记录按天数清理，RUNNING/RESTORING 受保护；删除走"数据库认领 → 删文件 →
  删记录"的幂等协议，孤儿文件按宽限期回收；新增 `POST /backups/purge`、
  `GET /backups/retention` 与每小时定时清理；手工删除复用同一协议。V4 迁移新增
  `backup_record.delete_state/delete_claimed_at` 与 `db_instance.backup_retention`。
  10 例单测 + 真实 MySQL 验证（保留 2 个、RESTORING 保护、孤儿回收、两实例并发清理）。
  真实环境暴露并修复两处单测未能发现的问题：JPQL 枚举比较未生效（改原生 SQL）、
  `@Modifying` 缺事务导致 500。
- **G0-1 验收证据（真实 MySQL + 跨实例 E2E）**：MySQL 8.0.39 上验证 V3 迁移
  （5 列 + 索引 + 默认值，重复启动时 Flyway 报 up to date）；两台控制面实例
  （8080/8081，同库）并发恢复同一备份，实测 200 + 409，恢复耗时 2,857 ms、
  restoredKeys=20,520、DBSIZE 与键值核对一致；损坏备份文件返回 502 且
  restoreStatus=FAILED、restoredKeys=100、备份状态仍 SUCCESS，修复后重试 200；
  45 分钟僵尸 RESTORING 被标记 FAILED 后放行；恢复中导出（跨实例）返回 409。
  证据归档 `docs/planning/g0-1-acceptance-evidence.md`，复现脚本
  `console-web/scripts/g01-e2e-*.mjs`。
- **G0-1 恢复互斥与恢复状态机（ADR-0366）**：新增 `RestoreStatus` 与
  `backup_record` 的恢复字段（V3 迁移），恢复与导出按实例互斥（恢复中导出 409、
  备份中恢复 409、二次恢复 409），恢复状态与备份状态分离，失败记 `FAILED` +
  已回放键数，30 分钟僵尸状态自动回收。新增 `BackupServiceRestoreTest` 6 例，
  并发用例在移除守卫后实测失败、恢复守卫后通过；控制面全量 99 例 0 失败。
- **产品化路线图**：新增 `docs/planning/productization-roadmap.md`，按既有 RFC-0002、
  能力分层基线（PRODUCT/EXPERIMENTAL/ADAPTER）、质量门禁与 GA 运维闭环，
  给出 G0 单机生产就绪（含本次审计的恢复互斥/备份保留/密钥强制等 7 项）、
  G1 Operator 真实动作、G2 真实对象存储、G3 能力转正、G4 发布五个阶段，
  含关键路径、依赖、51–75 人日工作量与三项"不能靠改代码解决"的事项。
- **项目缺口审计**：新增 `docs/review/project-gap-audit.md`，代码走查确认无 TODO 桩、
  UnsupportedOperationException 均为设计内显式失败；列出 6 项真实缺口——
  恢复无并发保护且无进行中状态、恢复非原子且无部分成功标记、备份无保留清理、
  JWT 生产默认密钥、备份目录无磁盘水位检查、/actuator/info 匿名可读，
  并给出三项最小收尾包（恢复互斥、备份保留、密钥强制）。
- **UML 架构与时序图集**：新增可从源码追溯的架构图、核心存储类图、INFO 可观测时序图、备份恢复时序图及集群/Raft/事务协调示意图（Mermaid 源 + SVG/PNG）。
- **系统设计与工程验证说明（论文底稿）**：新增 `docs/design/system-design-and-verification.md`
  （10 章 + 2 附录：背景/架构/存储引擎/冷热分层/分布式/可观测性/工程质量/性能实测/
  缺陷矩阵/局限性，附证据索引与论文拆分建议）与三张矢量图（SVG+PNG）：
  总体架构、存储数据流、故障恢复流程。全部数字标注测试环境与统计口径，
  已验证/未验证能力分列。
- **Phase 10 复核整改（TD-104/105/106）**：备份操作补齐审计（`CREATE_BACKUP` /
  `RESTORE_BACKUP`（含失败）/ `DOWNLOAD_BACKUP`）；数据库不可用由 500 改为
  **503 + 50300**（仅限事务创建/连接获取/资源不可用三类异常，文案不暴露内部细节）；
  WAL 增加 `dirty` 标记，空闲期不再每 500ms 做无意义 flush+fsync；
  E2E-7 补时间范围筛选与失败动作断言、E2E-5 补"回放数 == keyCount"不变量与批量抽样。
  新增 `ADR-0365` 明确备份恢复语义（合并式、幂等、部分失败不回滚）。
  实测：落盘延迟 403–421ms（10 轮）、空闲 2s 文件大小不变、DB 断连 5046ms 返回 503、
  恢复后 108ms 自愈。
- **SSTable 清单加固（TD-100 / Phase 9）**：`INFO sstables` 新增
  `sstable_key_order:bytewise`（声明比较器语义）与 `first_text/last_text`
  （非可打印字节转义、64 字节截断）；控制面新增 `keyOrder` 与
  `firstKeyBase64/lastKeyBase64`（无损原始字节，旧内核自动回退解码）；
  抽屉支持按 ID/键数/大小排序、超 50 张分页、悬停查看完整键范围与 Base64、
  一键复制原始 Key、BYTEWISE ORDER 徽标；修复"请求失败时残留上一实例数据"。
  新增 `SstableInventoryScaleTest`（1/10/100/1000 张表 + Flush/Compaction 并发一致性）
  与 `SystemTablesApiTest`（401/404/502）。实测 1000 张表：快照 52µs、渲染 2.2ms、
  控制面解析 9.1ms、JSON 143KB。
- **SSTable 下钻（TD-099）**：新增 `INFO sstables` 按需段落（id/键数/字节/键范围，Base64 键边界，
  **不进全量 INFO**）与控制面 `GET /system/tables`；运行总览的"N 个表"改为可点击，
  Drawer 展示每张表的 keys/大小/键范围，含加载/错误/空态。内核新增 3 例渲染测试，
  控制面新增 4 例解析测试。
- **键分布与存储构成（TD-098）**：`INFO # Tiering` 增加 `tiering_hot_keys`（精确）、
  `tiering_cold_entries`（表条目累加，上界）、`tiering_hot_key_share`；控制面与前端类型同步；
  运行总览新增「存储构成」面板（容量条 + 键条 + 去重键总数），并标注冷层条目含历史版本。
- **可观测性验收（Phase 7 / TD-097 / ADR-0364）**：INFO 路径改为**节流刷新**
  （200ms 内复用 gauge，成本 O(表数)、无目录扫描）；一次 INFO 渲染只取**一个存储快照**，
  `# Memory` 与 `# Tiering` 数值时间一致；新增 `tiering_flush_in_progress` /
  `tiering_compaction_in_progress` 与前端"进行中"脉冲标记；控制面新增
  `tieringReported` 以区分"未上报"与"真实为零"，实例离线时指标显示 `—`。
  新增验收脚本（性能 / 隔离 / 生命周期 / 三态截图）与报告
  `docs/testing/phase7-observability-qualification.md`：
  生命周期 12/12、隔离 18/18、INFO 轮询对 p99 无可见影响（0.537→0.503ms）。
- **延迟分位与 Compaction 指标（TD-096 / ADR-0363）**：内核新增延迟直方图
  （17 个固定桶 + 60 秒滚动窗口，P50/P95/P99/max，桶上界以实测 max 封顶）与
  SSTable 合并回调计数（次数/输入字节/输出字节/平均耗时）；`INFO` 追加
  `latency_*_ms` 与 `tiering_compaction_*`；运行总览延迟卡改为 **P95** 主数值
  （附平均/P99），分层区页脚展示 Compaction 次数与"输入→输出"字节。
  新增 `LatencyHistogramTest` 4 例与 INFO 用例 1 例。
- **存储分层指标与可视化（TD-095 / ADR-0362）**：内核 `INFO` 新增只读段落
  `# Tiering`（MemTable 用量/条目、SSTable 数量与磁盘占用、冷热占比、Flush 次数与字节、
  迁移待处理/成功/失败、BlockCache 命中率/淘汰）；控制面 `LiveMetrics` 增加 15 个字段；
  运行总览新增"存储分层"流水线（MemTable → Flush → SSTable → BlockCache + 冷热占比条），
  数据全部来自内核真实计数，未接线时页面显式提示"未上报"而不是显示 0。
  在线终端改为连续会话流（去掉每段回复边框、错误行红字、支持展开）；
  实例页新增真实聚合摘要条；图表纵轴改为 1/2/5×10ⁿ 整数上界，消除非整数刻度。
  内核新增 2 例 INFO 用例；控制面契约与前端类型同步。
- **控制台全面视觉重构：Light-first 产品化界面（TD-094）**：彻底改为浅色主题
  （移除 dark 变量注入），以 neutral + hairline + 排版建立层级，主按钮改墨色；
  重做登录页（品牌陈述 + 表单，无插画/网格）、应用外壳（236px 分组侧栏 + 52px 顶栏）、
  运行总览（状态条 → 6 列指标带 → 存储水位 → 图表 → 明细，取消彩色卡片）、
  在线终端（浅色页面中的深色工作区，原生输入 + 历史列表）、键空间（筛选入面板、去掉固定高度）、
  告警（合并观测/阈值列，消除横向截断）、系统信息（定义列表观感）等页面。
  新增 `scripts/ui-regression.mjs`（11 项功能回归，全部通过）与 10 张 1440×900 截图。
- **控制台视觉规范与界面重做（TD-093）**：新增设计令牌（`styles/tokens.css`）与
  `docs/design/console-ui-design-system.md`；重做应用外壳（分组侧栏、52px 顶栏、
  去重复标题）、登录页（左右分栏 + 网格底纹）、仪表盘（细线图表、统一配色、等宽数值）、
  系统信息（四卡一行）；表格空态统一为 `EmptyState` 组件；移除渐变卡片 / emoji 图标 /
  胶囊标签 / 路由淡入动画。新增 Playwright 截图脚本与 7 张页面截图。
- **系统信息页（TD-092）**：新增 `GET /system/info`（`INFO` + `CONFIG GET *`
  只读快照），前端新增「系统信息」页：服务端/连接/内存/命中率卡片 + 键空间表 +
  只读配置表；部分段落取不到时以 `warnings` 提示而非整体失败。新增 4 个服务层用例。
- **备份异步化 + 并发 409（TD-091）**：`POST /backups` 改为提交任务后立即返回
  RUNNING 记录（`backupExecutor` 线程池执行），同实例已有 RUNNING 任务时返回
  `40900`，超过 30 分钟的僵尸任务自动标记失败；前端提交后每 2 秒轮询，
  成功后提示键数、失败显示原因。新增 4 个服务层用例。
- **审计筛选与 CSV 导出（TD-090）**：`GET /audit` 支持动作/操作人模糊匹配、结果、
  时间区间；新增 `GET /audit/export` 输出 UTF-8 BOM CSV（最多 10000 条）；
  前端审计页增加筛选栏与「导出 CSV」；新增 6 个接口用例。
- **键空间可写扩展（TD-089）**：新增 `PUT/DELETE /keys/hash-field`（hash 单字段增改删，
  字段不存在返回 404），前端键详情抽屉对 hash 提供可编辑表格（逐字段保存/删除/新增）；
  `PUT /keys` 增加类型守卫（非 string 键返回 400 并提示改用对应入口）。
  list/set/zset 保持只读并在界面标注。新增 8 个服务层用例。
- **OpenAPI 契约与前端类型生成（TD-088）**：控制面接入 `springdoc`
  （`/v3/api-docs`、`/swagger-ui`），`OpenApiSnapshotTest` 与入库的
  `docs/api/openapi.json` 比对防契约漂移；前端 `npm run gen:api`
  由该文件生成 `src/api/schema.d.ts`；发布门禁新增"契约漂移检查"
  （`gen:api` 后 `git diff --exit-code`）。
- **自助修改口令（TD-087）**：`POST /api/v1/auth/password`（校验原口令、
  禁止与旧口令相同、审计留痕），前端顶栏下拉新增"修改口令"对话框。
  任意角色均可使用，不再依赖管理员重置。新增 5 个接口用例；控制面共 50 例。
  JWT 无状态，改密后已签发令牌在过期前仍有效（已知限制，待引入令牌版本号）。

- 可复现基准体系（docs/benchmark/reproducible-benchmark-guide.md +
  scripts/reproducible-benchmark.sh）：把四组简历核心数字固化为固定
  workload/轮次/环境快照协议；新增 NetworkEndToEndLatencyBenchmarkTest
  （1 连接 × pipeline 1 × 10K 数据集 × 5 轮）补齐网络端到端 0.19ms
  的连接数/pipeline 口径；首次复现已记录（内存 1M P99≈1.5μs、网络
  P99≈0.36–0.42ms、mmap 1M 随机≈1.8x）。
- 测试度量口径明确（docs/testing/measurement-conventions.md）：
  “14950”定义为 Surefire Tests run **执行次数**（含参数化
  invocation，XML `<testcase>` 总数实测 14950），源码测试方法
  约 6,736 个（5104 `@Test` + 1632 `@ParameterizedTest`）；
  文档/简历统一表述，禁止写作“14950 个独立测试场景”。
- RFC-0002（v4.2.0 Production Hardening）：K8s Operator 生产化、
  真实对象存储/市场 ADAPTER 补证、SQL/向量/SaaS 转正与发布收尾
  方案已保存（Proposed，待评审）；获批前不开展实现。

### Fixed

- RPC 真实缺陷修复（ADR-0354）：`MultiRaftTransport` /
  `NettyRaftTransport` 此前对 ERROR 帧无条件按 RESPONSE 解码，组注销
  时错误文本前 8 字节被解析成巨大 term 并污染全集群 Raft 状态
  （term≈7.9e18，多数派无法形成，propose 悬挂）；现改为响应类型
  校验后再解码，类型不匹配按对端失败处理；新增
  errorFrameFailsInsteadOfCorruptingTerm 回归测试，注销/关端点后
  多数派提交 + term 健全断言，本地 10/10 通过。
- CI 加固（kind-e2e）：kind-action 等待 300s + 集群 API 就绪校验步骤，
  诊断步骤 `|| true` 不决定 job 结果（吸收 235c2b8 慢 Runner 集群
  未就绪的瞬时故障）。
- 元数据提案超时加固（ADR-0353）：MetadataRaftGroup.write 的 propose
  有界超时 5s → 15s（与 ReplicatedStorageEngine 对齐），消除慢 Runner
  上 MetadataPersistenceTest 的 TimeoutException；kind-action `wait`
  参数修正为 `300s`（原 `300` 无单位导致 kind 创建失败）。
- RaftNodeSnapshotIntegrationTest 稳定化：快照压缩断言改为有界等待
  “任一节点日志已压缩”（循环结束瞬间快照可能尚未落盘，develop 偶发）。
- 环境 flaky 根治（ADR-0353）：`MetadataRaftGroup.write` 在选举窗口
  有界等待 leader（1s）而非 fail-fast，慢 Runner 下不再瞬时报
  `no metadata leader`；块设备满盘断言改为 ≥32KB 多块 WAL 负载 +
  16KB 同粒度探针，且探针 ≥2 块（8KB）并强制落盘
  （FileChannel.force(true)），消除“剩 1 块可用时单块探针合法成功”、
  延迟分配与 inline/元数据块吸收 ENOSPC 的语义缝隙；
  `shard-tests.sh` 改为 3 分片全量轮转，重型分布式测试不再集中于
  shard 0/1；jepsen-e2e 编译与镜像构建增加 3 次重试（吸收
  Maven Central / BuildKit 瞬时故障）。新增
  MetadataRaftGroupWriteTest 2 项。
- 生产链原子字符串操作透传（ADR-0351）：实践运行验证发现
  `SETEX→TTL` 恒为 -1，根因是 Main.java 四个存储装饰器只实现
  StorageEngine，命令层 `instanceof AtomicStringOps` 失败后静默
  回退 get+put。引入 `AbstractStorageDecorator` 基类并让
  HotKey / Tiering / Tracking / Vector 装饰器继承，原子写同步
  注入缓存失效、背压、热度统计与 VECTOR 索引维护；新增生产链
  回归测试（SETEX/EXPIRE/PERSIST/INCR/APPEND/GETSET + 热缓存失效）。
- 集群复制原子操作闭环（ADR-0352，TD-081 关闭）：ReplicatedStorageEngine
  实现 AtomicStringOps，Raft 日志新增 ATOMIC 命令（INCREMENT/APPEND/
  GETSET/GETDEL/SETNX/EXPIRE/PERSIST），apply 阶段确定性执行并回传
  结果；领域错误（如 INCR 非整数）回传而不悬挂；Leader 切换/日志
  重放后副本一致；Redis Cluster 网关 TTL/INCR/APPEND/GETSET/SETNX/
  GETDEL 恢复原子语义；新增 ReplicatedAtomicOpsTest 14 项。

## [3.7.1] - 2026-08-14

### Fixed

- 真实 GitHub Runner 门禁连续多轮全绿（build / test / transaction-e2e /
  release 7/7），TD-048/049 获得真实执行证据；
- GHCR 镜像命名：统一为 `ghcr.io/holylaw7/tiering-kv`
  （owner 必须为 GitHub 用户名全小写）；
- 依赖漏洞：netty 4.1.136.Final / slf4j 2.0.17 / logback 1.5.34，
  Trivy 0 漏洞；
- 容器入口契约：事务 compose 与 K8s start.sh 显式 TxnRuntimeMain；
- CI 稳定化：TestPorts 进程内安全端口分配器（16 个 freePort 调用点
  迁移）、surefire 失败重跑、Docker BuildKit 瞬时 EOF 构建重试、
  benchmark 组与功能门禁分离（release 补全 71 类）、build 与全量测试
  解耦、surefire 堆 1g→2g；
- 发布说明脚本：移除无条件 v1.0 模板（曾污染所有版本 body）。

## [4.1.0] - 2026-08-16

### Added

- ADR-0344（P3 可观测性收口）：observability 注册表（向量/复制/
  多模型/备份）+ INFO sections + `/metrics/prometheus` 端点；
  复制/多模型喂数与 OTel 列为 Phase 增量。
- P3 可观测性收口实现：io.tieringkv.observability 4 个注册表 +
  ObservabilityRegistry（INFO vector/replication/multimodel/backup）、
  MetricsExporter.exportAll、ConsoleRestServer `/metrics/prometheus`
  （token RBAC）、VectorIndexSyncStorageEngine 与
  BackupManager/RestoreManager additive 喂数；全量回归
  14897 次测试执行（Surefire 口径）
  0 failures，真实 Runner 门禁 3/3 全绿。
- P3 可观测性增量（ADR-0345）：复制管线喂数（ReplicationPipeline/
  BidirectionalPipeline 注入 ReplicationMetricsRegistry，attach
  LagTracker + 复制/抑制/冲突计数）、多模型命令喂数
  （JsonCommand/MultiModelCommand/TimeSeriesCommand + CommandRegistry
  新重载：JSON 写/校验失败/TS 写/字节）、W3C traceparent 透传
  （Tracer.startW3c/injectTraceparent/extractTraceparent，零依赖
  OTel 兼容）+ TracingMetricsRegistry + INFO tracing section +
  GatewayRuntime 命令 span（同步路径）；全量回归
  14907 次测试执行（Surefire 口径）0 failures。
- P3 收口：向量 checkpoint 水位（VECTOR.CHECKPOINT → 计数/watermark
  + Prometheus）、备份纳入向量索引与复制水位（BackupManager 可选
  VectorIndexStore + RestoreManager.restoreVectorIndex +
  BackupMetricsRegistry attach LagTracker）、CI 卫生（build/test/
  transaction-e2e 加 concurrency 取消重复、Maven cache、超时与
  surefire/容器日志证据 artifact 上传；测试分片/JFR 登记 TD-051 缓行）；
  全量回归 14910 次测试执行（Surefire 口径）0 failures。
- P4a 多模块拆分评估（ADR-0346，TD-001 关闭）：源码级依赖矩阵
  结论保持单模块（protocol 零依赖、protocol→storage→command→network
  主链单向无环；cluster/observability 横向耦合登记为结构债务），
  新增 PackageBoundaryTest（4 项）固化边界，未来拆分路径已记录。
- P4b JDK 21 正式升级（ADR-0347）：maven.compiler.release 21、
  CI 全部 workflow temurin 21、容器镜像 maven/eclipse-temurin 21；
  JDK 21 本地全量 14914 次测试执行（Surefire 口径；3 个时序 flaky
  单独重跑 47/47 通过）。
- P4c 命令表驱动重构（ADR-0348）：CommandCatalog 默认命令表
  （129 项，info/exec/command 动态注册，注册表冻结 132 不变），
  CommandRegistry 删除内联 130 行；CommandCatalogTest 3 项；
  JDK 21 全量 14917 次测试执行（Surefire 口径）0 failures。
- TD-038 关闭：CLUSTER ASK 迁移语义闭环——ASKING 命令（Redis
  single-shot）+ 迁移中 slot asking 直通读写；UnifiedClusterGateway
  executeWithAsking + ClusterCommandHandler handleCommand；
  GatewayIntegrationTest +2（askingAllowsMigratingRead/askingIsOneShot）。
- TD-051 关闭：CI 测试分片（scripts/shard-tests.sh 类列表均分 2
  shard，防假绿）+ JFR 采集管线（surefire tieringkv.argline 可选
  JVM 参数 + jfr-smoke job + .jfr artifact）；本地验证分片 633 类
  均分、JFR 557KB 生成成功。
- 依赖漏洞升级（v4.1.0 发布门禁 Trivy 暴露）：jackson-databind
  2.18.2→2.18.9（CVE-2026-54512/13/14/15/59888/59889）、fabric8
  6.9.2→6.13.4 + okhttp/logging-interceptor/mockwebserver
  3.12.12→4.12.0 + okio 1.15.0→3.6.0（CVE-2021-0341/CVE-2023-3635）；
  operator 测试 7/7 兼容验证，全量 14918 次测试执行（Surefire 口径；
  1 个已知 ChaosValidation flaky 单独重跑 17/17 通过）。
- CI 分片均衡修复（v4.1.0 发布门禁）：字母取模把全部重型 Raft/
  事务测试集中到单一 shard 导致慢 Runner 超长；改为三分片——
  重型分布式包（cluster/transaction/txn/mvcc/replication/runtime/
  distributed/sharding）拆到 shard 0/1，轻量包进 shard 2
  （84/85/466，并集=全量 635 无重叠）。
- 收尾技术债处置：TD-015 关闭（ADR-0349 评估：维持分段 RWLock +
  Hot Cache，替代路径为段细粒度化/复制读扩展）；TD-046/049 标记
  维护期跟踪项（环境受限）。
- 容器级磁盘故障闭环（ADR-0350，TD-046/049 关闭）：事务 compose
  txn-meta `/data` 支持 `${TIERINGKV_BLOCK_MOUNT}` bind 真实 loop
  设备；新增 RealContainerDiskChaosTest（故障期 SET 必须失败、
  恢复期必须成功）；CI block-device-chaos job 执行 disk-full /
  readonly 注入与恢复闭环（真实 Runner 验证）。

- v4.0 M1 向量存储接入（ADR-0319）：VectorIndexFile（magic/version/
  CRC + 原子写）、VectorIndexStore（checkpoint/load/rebuild）、
  VectorIndexMmapReader（MappedFile + BlockCache）、向量命令族
  VECTOR.ADD/SEARCH/DEL/LEN、SQL 向量索引接线与混合检索；
- v4.0 M2 多模型编码（ADR-0320）：ValueType JSON / TIME_SERIES /
  VECTOR（类型字节 6/7/8，1–5 冻结）、MultiModelCodec + RESP3 映射、
  多模型值命令 JSON.SET/GET、TS.ADD/GET/LEN、VECTOR.SET/GET、
  VECTOR 值自动索引、WAL/SSTable/迁移/复制闭环、TTL 语义验证、
  RESP3 连接级接线。
- v4.0 M3 跨集群复制接线（ADR-0321）：REPLICATION RPC 消息类型、
  ReplicationEventCodec（CRC32C）、LwwConflictResolver（timestamp +
  cluster id + seq 幂等）、CrossClusterSink/Channel、水位持久化
  （CrossClusterWatermark 原子落盘 + 重启续传）、ReplicationPipeline
  串联（CrossClusterReplicaSink）、分区/恢复混沌与一致性验证接线。
- v4.0 M4 生产收口（ADR-0322）：CapacityModel（四维容量估算）、
  Operator 集群状态机 + 多集群拓扑/复制计划器、Jepsen 外部化脚本与
  CI job、冷/热性能基线（BlockCache 6.3x）、benchmark.sh 真实入口、
  v4.0.0 发布支持；M4 增强：真实客户端 RESP Jepsen 链路、多集群
  故障切换演练、K8s controller 接线（fabric8 kubernetes-client：
  CRD 模型 + Reconciler + Operator Watch/状态回写）；真实 Runner
  门禁 7/7（v4.0.0-rc1）。
- P1a 存储引擎：迁移队列批量/准入/动态 worker（ADR-0325）、
  Leveled compaction（ADR-0323）、MemTable 轮转 + FlushScheduler
  生产接入（ADR-0324）；
- P1b 缓存/淘汰：ARC byte 容量（ADR-0326）、Segment LFU + Async
  Buffer（ADR-0327）、HotCache version check（ADR-0328）。
- P1d v4 模块增强：HNSW 多层图检索（ADR-0332，20K×64 P99 0.847ms
  vs 旧暴力 9.9ms、召回 ≥0.9、带版本序列化）、复制流水线增强
  （ADR-0333：批量帧 + sendBatch/sendAsync metrics、水位周期
  checkpoint、ConflictResolver 接口 + LWW 实现）。
- P2 功能深度（第一交付）：BIT 命令族（ADR-0334：SETBIT/GETBIT/
  BITCOUNT/BITPOS/BITOP，位图即字符串 + BYTE/BIT 范围 + 原子 TTL
  保留）与 GEO 命令族（ADR-0335：GEOADD/GEOPOS/GEODIST/GEOHASH/
  GEOSEARCH/GEORADIUS(BYMEMBER)，ZSET + 52 位 geohash score 存储，
  Redis 官方文档基准 sqc8b49rny0/sqdtr74hyu0 与 Palermo–Catania
  166274.1516m 通过；ZSCORE 大整数修复：≤2^53 输出长整型）。
- P2 功能深度（第二交付）：JSON 路径命令族（ADR-0336：JSON.SET/
  GET/DEL/TYPE/ARRAPPEND/ARRLEN/OBJKEYS/OBJLEN/STRLEN/NUMINCRBY，
  扩展注册表；jackson-databind 2.18.2 + 自研 Redis JSON 路径子集
  `$`/`.field`/`[n]`/`.*`/`[*]`/`..`；SET 支持 NX/XX 与中间对象
  创建、变更命令原子执行并保留 TTL；RedisJSON 文档示例路径语义
  通过）。
- P2 功能深度（第三交付）：时序命令族（ADR-0337：TS.RANGE 范围 +
  AGGREGATION 桶聚合 AVG/SUM/MIN/MAX/COUNT/FIRST/LAST + COUNT、
  TS.INCRBY 同刻累加/新刻追加原子写、TS.MRANGE 全部 TS 键多键查询、
  TS.REDUCE 全序列聚合扩展；复用 TIME_SERIES 冻结编码，桶按
  floorDiv 对齐）。
- P2 功能深度（第四交付）：向量多集合命名空间（ADR-0338：
  VectorCollectionRegistry 集合隔离 + dirty 跟踪 + `<collection>.
  tvif` 原子 checkpoint + loadAll 恢复 + 自动刷盘；VECTOR.ADD/SEARCH/
  DEL/LEN 支持 `COLLECTION <name>` 前缀（缺省 default 向后兼容）+
  VECTOR.LIST/DROP/CHECKPOINT；VectorSqlSearch.bindCollection 集合
  感知混合检索）。
- P2 功能深度（第五交付）：跨集群 2PC（ADR-0339：
  CrossClusterTxnCoordinator/Participant，ChangeEvent 追加
  TXN_PREPARE/TXN_ROLLBACK（旧 ordinal 冻结），PREPARE 暂存 →
  决策先行（CrossClusterDecisionLog 携带 mutations + CRC）→
  COMMIT 按 LWW 收敛；PREPARE 失败全回滚；recover 幂等补提交；
  双 endpoint E2E 通过）。
- P2 剩余项：OBJECT/ACL/SCRIPT 命令族（ADR-0340：OBJECT
  ENCODING/REFCOUNT/IDLETIME/FREQ 类型映射、ACL 只读子集
  WHOAMI/LIST/CAT/GETUSER、SCRIPT LOAD/EXISTS/FLUSH SHA1 注册表；
  EVAL/EVALSHA 显式 scripting engine not available（无 Lua，
  诚实登记）；默认注册表 127 → 132）。
- P2 收官：RESP3 完整类型（ADR-0341：RESP3 null 编码 `_`、
  HELLO 3/CONFIG GET/HGETALL → Map、SMEMBERS/SINTER/SUNION/SDIFF/
  SPOP count → Set、字节级 wire 双口径测试；修复 SRANDMEMBER 正值
  计数去重抽取与负值保留重复的 Redis 语义）。

### Changed

- 技术债审计（2026-08-15）：关闭 12 项已解决 TD（008/009/010/011/
  016/017/019/032/033/035/037/048），开放 18 → 6 项
  （TD-001/015/038 部分/044/046/049，后四项属 P3 真实故障注入）。
- P3 真实磁盘故障注入（ADR-0342）：block-device-chaos.sh 修正
  （loop 自动分配 + dd 真实填满 + slow 优雅跳过 + cleanup 幂等）、
  RealBlockDeviceExerciseTest（baseline/disk-full/readonly 三场景
  WAL 写入→恢复闭环，Linux+环境变量门控）、CI block-device-chaos
  job 完整接线。
- P3 真实网络混沌（ADR-0343）：事务栈镜像安装 iproute2（修复
  container-chaos partition 因缺 tc 静默 no-op）、network-chaos.sh
  delay/loss/partition/recover + 应用后 qdisc 校验、RealNetworkChaosTest
  （真实 RESP 链路三阶段演练）、CI container-e2e 全阶段接线。

### Fixed

- ADR-0350 容器级演练发现：TXN_METADATA RPC 返回 ERROR 帧时，
  coordinator 的 `thenApply(frame -> 1L)` 未检查帧类型，磁盘满等
  元数据故障下事务**静默成功**；新增
  `CoordinatorRuntime.decodeMetadataDecision` 校验 ERROR 帧并使
  提案失败传播（SET 正确失败，不静默提交）。
- ADR-0350 容器级演练修正：ext4 默认 5% 保留块使 root 容器进程在
  “磁盘满”时仍可写入；`mkfs.ext4 -m 0` 归零保留块，ENOSPC 对
  容器内进程真实生效（block-device-chaos.sh setup）。
- ADR-0350 容器级演练修正：单次大块 dd 在 ENOSPC 处留下文件系统
  余量（实测 636K，事务元数据小写入仍可成功）；disk-full 改为
  无限 1K 小块填充 + `stat -f %a` 校验 ≤1 块；容器级再以 root
  视角在 /data 内补一轮填充；JVM 层可用空间断言放宽到 ≤4096B
  （ext4 对非 root 调用者保留最后一小块）。
- ADR-0350 容器级演练发现真实一致性缺陷：ext4 delayed allocation
  下 txn-meta 元数据日志 append 的 `write()` 只进 page cache，
  ENOSPC 延迟到落盘，Java `flush()` 感知不到——磁盘 100% 满时
  事务仍报成功；`TransactionMetadataService.appendLog` 增加
  `FileDescriptor.sync()`（fsync），磁盘满时 append 真实失败并
  经 ERROR 帧传播，SET 正确失败（同时强化元数据日志持久化）。
- ADR-0350 容器级演练语义修正：磁盘满时已有块内小追加（元数据
  ~300B）不触发新块分配，ENOSPC 合法不生效；容器级 disk-full
  断言改为“新块分配必须失败”（probe）+ 恢复后一致，readonly
  保持“SET 必须失败”强断言。

- P3 真实 Runner 门禁暴露：后端容器缺 NET_ADMIN 导致
  `tc qdisc add` 返回 `Operation not permitted`；docker-compose
  transaction 栈四后端服务（coordinator/participant-a/
  participant-b/meta）`cap_add: [NET_ADMIN]`，netem 注入在
  container-e2e 真实生效。
- P3 真实 Runner 门禁暴露：`GatewayRuntime`（ADR-0093）按行解析
  命令，无法处理 RESP 数组（`RespClient` SET/GET 全部返回
  `-ERR unknown command`）；改为 RESP2 数组解析 + 标准响应编码，
  新增 GatewayRuntimeRespTest（7 项），container-e2e 冒烟改为
  读取并断言 `+OK`/`$2`/`v1`。
- P3 真实 Runner 门禁暴露：`CoordinatorRuntime.start` 的
  `MultiRaftEndpoint` 地址表仅含自身，metadata/participant RPC
  全部 `unknown peer`，SET 后连接被重置；地址表现注册 metadata
  与全部 region host（createUnresolved + Docker DNS），新增
  CoordinatorRuntimeAddressesTest（2 项）；网关连接错误输出到
  stderr 不再静默；冒烟有界重试吸收 Raft 就绪竞态。
- P3 冒烟脚本修正：RESP 行尾 `\r\n` 使 bash `read` 保留 `\r`，
  `+OK\r` 断言失败；且 `$'\r\n'` 的单引号会提前终止 workflow
  内嵌 `bash -c '...'` 的外层单引号参数（CI 零输出静默失败）；
  冒烟逻辑独立为 scripts/container-smoke.sh（可执行文件，
  无嵌套引号问题），读取用 `IFS=$'\r\n'` 剥离 CR。
- WAL 恢复只读语义（ADR-0342 真实 Runner 演练发现）：
  RecoveryManager.truncateTail 干净尾部不再以 WRITE 打开，只读
  文件系统上崩溃恢复可完成；新增 RecoveryManagerReadonlyTest。

### Fixed

- RESP3 编码：`RespEncoder.writeV3` 补充 RespArray 分支，数组内
  RespDouble 不再回退为 RESP2 `:` 整数风格（v4 M2 接线发现）；
- RPC 分发：REPLICATION 帧路由到业务 handler（v4 M3 接线发现）。

### Added

- `.codex/` 工程控制中心：MASTER_PROMPT / DEVELOPMENT_RULES / AGENT_CONTEXT /
  CODE_REVIEW_RULES / RELEASE_RULES / tasks（phase0–phase4）。
- docs 知识库：requirements/acceptance、architecture（overview + storage +
  network + concurrency）、design（protocol/memory/lsm/bitcask/eviction）、
  benchmark（计划 + 报告占位）、review、operations。
- src/main 模块骨架（network/protocol/command/storage/cache/scheduler/
  memorypool/metrics/config）、tests（unit/integration/stress/chaos）、
  benchmarks（throughput/latency/memory/migration）。
- 工程设施：scripts（build/benchmark/stress-test/release）、config
  （tiering-kv.yaml/benchmark.yaml）、examples、tools、.github/workflows
  （build/test/benchmark）。
- 根级文档：CONTRIBUTING.md、LICENSE（待定占位）。
- ADR-0004（缓存策略）、ADR-0005（持久化格式）。
- Phase 1 RESP 协议：RESP2 编解码（RespValue / RespDecoder / RespEncoder）、
  增量解析、pipeline、inline 命令、协议错误处理与防注入编码。
- Phase 1 命令层：PING / ECHO / SET / GET / DEL / EXISTS、命令注册表、
  KVStore 接口 + InMemoryKVStore。
- Phase 1 网络层：Netty TCP 服务端（TieringKvServer / ConnectionInitializer /
  CommandHandler）与入口 Main。
- Phase 1 测试：协议/命令单元测试、TCP 集成测试（pipeline / inline / 并发 /
  二进制安全）、延迟冒烟基准。
- Phase 24 云原生生产发布：
  - 事务元数据 Multi-Raft（ADR-0095）：TxnMetadataNode / TxnMetadataClient /
    MetadataSnapshotManager，命令 Raft-first + decisionIndex；
  - 运行时生命周期（ADR-0096）：/health /readiness /liveness + 优雅停机；
  - 备份恢复（ADR-0097）：元数据快照 + MVCC 索引闭环；
  - 滚动升级（ADR-0098）：逐节点升级 + 追平等待 + quorum 保护；
  - Kubernetes 清单（StatefulSet / Service / ConfigMap / Secret / PDB /
    Gateway）+ CI 容器 E2E 工作流；
  - 关键修复：TxnRpcCodec 64KB 长度前缀溢出、并发快照一致性、零超时
    drain/catchup 语义；
  - 测试：新增 231 项；全量回归 **2238/2238 全绿**；
  - 基准（docs/benchmark/phase24-final-production-report.md）：事务 SET
    144–175K、跨区事务 45–83K、failover 164–303ms、恢复 ≈3ms。
- Phase 25 控制面 GA 闭环：
  - 元数据 Multi-Raft 网络化（ADR-0099，TD-050 关闭）：TxnMetadataNode
    接入 MultiRaftEndpoint 共享传输 + FileRaftLog/RaftPersistentState/
    Snapshot；META_PROPOSE/META_STATUS RPC；RpcServer 异步响应；
    TxnMetadataClient 网络模式（leader 轮询 + 重定向）；
  - 容器混沌（ADR-0100）：container-chaos.sh（kill 三类节点 + tc netem
    分区）+ CI 四 job；
  - 块设备混沌（ADR-0101）：block-device-chaos.sh（loop/dmsetup/fio/
    remount）+ 门控测试；
  - K8s 集群内验证（ADR-0102）：kind-e2e.sh + 门控测试 + 清单约束扩展；
  - 测试：新增 170 项；全量回归 **2408/2408 全绿**（+6 容器门控本地跳过）；
  - 基准（docs/benchmark/phase25-final-ga-report.md）：元数据提案
    657–1077 ops/s、并发 1393 ops/s、failover 110–118ms。
- Phase 26 v1 发布冻结与企业就绪：
  - 协议冻结（ADR-0103）：ProtocolVersion + ProtocolCompatibilityTest；
  - PITR（ADR-0104）：PitrWriteLog / WALArchiveManager / CheckpointManager /
    RestoreTimeline / MvccPitrRecorder；
  - CDC（ADR-0105）：ChangeEvent / CDCProducer / CDCConsumer /
    CDCCheckpoint（exactly-once）；
  - 安全（ADR-0106）：Permission / Role / CredentialManager；
  - Operator（ADR-0107）：TieringKVClusterSpec / OperatorPlanner /
    TieringKVController + CRD；
  - CLI 与发布：tierctl（七命令）+ release.yml + release-notes.sh；
  - 测试：新增 293 项；全量回归 **2701/2701 全绿**（+6 门控跳过）。
- Phase 27 跨地域复制与企业集成：
  - Multi-Region Replication（ADR-0108）：ReplicationPipeline /
    ReplicaState / LagTracker / ConflictDetector；
  - Geo 事务（ADR-0109）：GeoDecisionLog / GeoRegionTxnClient /
    GeoTransactionCoordinator；
  - RBAC 接线（ADR-0110）：GatewayAuthSession / CommandPermissionGuard /
    RpcPermissionGuard；
  - PITR 保留（ADR-0111）：RetentionPolicy / ArchiveLifecycleManager；
  - CDC 多组（ADR-0112）：ConsumerGroup / CDCConsumerRegistry；
  - 探索原型（ADR-0113）：sql / vector / saas；
  - 测试：新增 264 项；全量回归 **2965/2965 全绿**（+6 门控跳过）。
- Phase 28 多主复制与高级查询引擎：
  - 双向复制 + CRDT（ADR-0114）：BidirectionalPipeline / VersionVector /
    LwwRegister / GCounter / GSet / OrSet；
  - 容灾（ADR-0115）：DrTopology / DrSwitchPlanner / DrDrillRunner；
  - SQL 引擎（ADR-0116）：hashJoin / 聚合 / GROUP BY / ExplainPlan；
  - HNSW + 混合检索（ADR-0117）：HnswIndex / HybridSearch；
  - SaaS 多租户（ADR-0118）：TenantRegistry / TenantAuditLog /
    TenantClusterPlanner；
  - RPC 帧级令牌（ADR-0119）：信封 v1 + RpcPermissionGuard 接线；
  - v1.1 发布流水线（release.yml 标签扩展）；
  - 测试：新增 251 项；全量回归 **3216/3216 全绿**（+6 门控跳过）；
  - 稳定化：提案超时 15s、元数据客户端重试 5 轮、混沌/基准门控防抖。
- Phase 29 分布式查询与地域规模验证：
  - 分布式 SQL（ADR-0120）：ShardPlanner / PartialAggregate /
    MergeAggregate / MergeJoin / DistributedExecutor；
  - 分布式向量（ADR-0121）：VectorShard / RebalancePlanner /
    VectorShardManager；
  - Geo CRDT 规模（ADR-0122）：CrdtScaleSimulator / HybridClockCalibrator；
  - 三地五中心与全球读（ADR-0123）：FiveRegionTopology / GlobalReadRouter；
  - SaaS 计量/市场（ADR-0124）：UsageMeter / BillingPlan / MeteredBilling /
    ClusterTemplate；
  - 分布式告警（Goal 7）：AlertRule / AlertManager；v1.2 发布流水线；
  - 测试：新增 255 项；全量回归 **3471/3471 全绿**（+6 门控跳过）。
- Phase 30 动态重分片与全球运维：
  - 动态重分片（ADR-0126）：ShardRouter / ReshardPlanner / ShardMigration；
  - 向量迁移（ADR-0127）：ShardMigrationExecutor；
  - SQL 写事务（ADR-0128）：SqlTxnParser / SqlTxnExecutor；
  - 全球读水位（ADR-0129）：GlobalReadRouter 水位提供者 + 陈旧度分位；
  - 账单导出（ADR-0130）：Invoice / InvoiceExporter / BillingPeriod；
  - 查询优化与容量（Goal 7/8）：PredicatePushdown / QueryCache /
    CapacityPlanner；v1.3 发布流水线；
  - 测试：新增 271 项；全量回归 **3742/3742 全绿**（+6 门控跳过）。
- Phase 31 自治重分片与全球多活：
  - 自动重分片（ADR-0132）：LoadProbe / AutoReshardController（熔断）；
  - SQL 写 2PC（ADR-0133）：SqlTxn2PcBridge；
  - 向量双写（ADR-0134）：VectorDoubleWriteRouter；
  - 全球 Active-Active（ADR-0135）：ActiveActivePipeline / ConflictMetrics；
  - 账单滚动（ADR-0136）：BillingScheduler；多云部署/迁移；
  - 企业控制台（ADR-0137）：ConsoleApi；v1.4 发布流水线；
  - 测试：新增 258 项；全量回归 **4000/4000 全绿**（+6 门控跳过）。
- Phase 32 生产接线与全球验证：
  - SQL 写 2PC 生产（ADR-0138）：SqlTxn2PcExecutor；
  - 控制台 REST（ADR-0139）：ConsoleRestServer；
  - 并发重分片（ADR-0140）：ConcurrentReshardExecutor；
  - 网关冲突审计（ADR-0141）：RegionAffinityRouter / ConflictAuditLog；
  - 自动选主/数据主权（ADR-0143）：LeaderSelector / ComplianceValidator；
  - v1.5 发布流水线（ADR-0142）；
  - 测试：新增 251 项；全量回归 **4251/4251 全绿**（+6 门控跳过）；
  - 稳定化：迁移/异步客户端全量负载容差、选主 Map 顺序无关断言。
- Phase 33 SaaS 商业化与自治运维：
  - SQL 写 2PC 真实协调器（ADR-0144）：SqlTxnCoordinatorAdapter →
    GeoTransactionCoordinator（决策日志 + 跨地域 prewrite/commit）；
  - 选主与 Raft term 联动（ADR-0145）：RaftAwareLeaderSelector；
  - 控制台 UI 原型（ADR-0146）：ConsoleUiService（RBAC 门控）；
  - SaaS 商业化（ADR-0146）：Subscription / MarketplaceCatalog /
    BillingSubscription；
  - AI 容量规划（ADR-0147）：TrendPredictor / AutoCapacityAdvisor；
  - 数据网格（ADR-0148）：DomainCatalog / FederatedPlanner /
    FederatedExecutor；
  - 全球流量治理（ADR-0149）：RegionQuota / PriorityRouter /
    TrafficPolicy；v1.6 发布流水线（release.yml）；
  - 测试：新增 319 项；全量回归 **4570/4570 全绿**（+6 门控跳过）。
- Phase 34 SaaS 产品化与自治运维闭环：
  - 控制台 SaaS 产品化（ADR-0150）：SaasConsoleApi / SaasConsoleUiService；
  - AI 自治闭环（ADR-0151）：AutonomousCapacityController /
    AutonomousTrafficController（护栏 + 熔断 + 回滚）；
  - 跨云联邦（ADR-0152）：CloudFederatedExecutor（数据主权联动）；
  - 合规自动化（ADR-0153）：RegulationMapper / ComplianceReport /
    AuditExporter；
  - 可观测性（ADR-0154）：Tracer / TraceSampler / TraceExporter /
    CostAttribution；
  - 商业化运营（ADR-0155）：MrrCalculator / TrialConversionTracker /
    ChurnDetector / CommercialAlert；
  - v1.7 发布流水线 + JVM 级生产门禁（ADR-0156）；
  - 测试：新增 356 项；全量回归 **4926/4926 全绿**（+6 门控跳过）。
- Phase 35 全球 AI 自治与合规即代码：
  - 全球受限自治（ADR-0157）：GlobalAutonomyOrchestrator /
    GlobalTrafficAutonomy（日预算/地域上限/熔断/回滚）；
  - 跨云物化视图（ADR-0158）：MaterializedViewManager（stale 标记）；
  - 合规即代码（ADR-0159）：RegulationVersion / RegulationVersionStore /
    ContinuousAuditPipeline；
  - 成本优化（ADR-0160）：WorkloadCostOptimizer；
  - 网络隔离（ADR-0161）：NetworkIsolationDomain / IsolationPolicy；
  - SLO 管理（ADR-0162）：SloManager / SloAlert；
  - v1.8 发布流水线 + JVM 级生产门禁 + 参数化边缘矩阵（ADR-0163）；
  - 测试：新增 360 项；全量回归 **5286/5286 全绿**（+6 门控跳过）。
- Phase 36 门禁收敛与自学习自治：
  - 门禁收敛 v2（ADR-0164）：Phase36ProductionGateTest + EdgeMatrix；
  - 自学习围栏（ADR-0165）：SelfLearningFence（放宽/收紧/熔断/审计）；
  - CDC 增量物化（ADR-0166）：CdcMaterializedViewRefresher；
  - 合规持续证明（ADR-0167）：AttestationChain（SHA-256 哈希链）；
  - 多云成本调度（ADR-0168）：CloudCostScheduler；
  - 网络策略即代码（ADR-0169）：NetworkPolicyDsl / PolicyCompiler；
  - SLO 预算容量 + v1.9（ADR-0170）：SloBudgetPlanner + release.yml；
  - 测试：新增 374 项；全量回归 **5660/5660 全绿**（+6 门控跳过）。
- Phase 37 多目标自治与跨云物化（v2.0 GA）：
  - 门禁收敛 v3（ADR-0171）：Phase37ProductionGateTest + EdgeMatrix；
  - 多目标围栏（ADR-0172）：MultiObjectiveFence（加权评分）；
  - 跨云远端物化（ADR-0173）：RemoteMaterializationManager；
  - 第三方证明（ADR-0174）：AttestationVerifier / AttestationExporter；
  - Spot 竞价（ADR-0175）：SpotAwareScheduler（中断惩罚）；
  - 策略审计（ADR-0176）：NetworkPolicyAudit / PolicyAuditView；
  - 多 SLO 谈判 + v2.0（ADR-0177）：MultiSloNegotiator + release.yml；
  - 测试：新增 380 项；全量回归 **6040/6040 全绿**（+6 门控跳过）。
- Phase 38 生产收敛与自治智能（v2.1.0）：
  - 门禁收敛 v4（ADR-0178）：Phase38ProductionGateTest + EdgeMatrix；
  - 远端状态持久化（ADR-0179）：RemoteStateStore（TD-064 关闭）；
  - 强化学习自治（ADR-0180）：ReinforcementAutonomy；
  - 物化视图生命周期（ADR-0181）：MaterializedViewLifecycle；
  - 签名证明（ADR-0182）：SignedAttestation / SignatureVerifier；
  - Spot 中断迁移（ADR-0183）：SpotMigrationPlanner；
  - 风险评分 + v2.1（ADR-0184）：PolicyRiskScorer / RiskDashboard +
    release.yml；
  - 测试：新增 393 项；全量回归 **6433/6433 全绿**（+6 门控跳过）。
- Phase 39 多智能体自治与生产验证（v2.2.0）：
  - 门禁收敛 v5（ADR-0185）：Phase39ProductionGateTest + EdgeMatrix；
  - 多智能体自治（ADR-0186）：MultiAgentAutonomy（联邦聚合）；
  - 自动分层（ADR-0187）：AutoTierManager；
  - 链上锚定（ADR-0188）：ChainAnchor / ChainVerifier；
  - Spot 市场预测（ADR-0189）：SpotMarketFeed / SpotRatePredictor；
  - 自适应加固（ADR-0190）：AdaptiveHardener；
  - Pareto 容量 + v2.2（ADR-0191）：ParetoCapacityOptimizer +
    release.yml；
  - 测试：新增 445 项；全量回归 **6878/6878 全绿**（+6 门控跳过）。
- Phase 40 拓扑感知自治与对象存储收敛（v2.3.0）：
  - 门禁收敛 v6（ADR-0192）：Phase40ProductionGateTest + EdgeMatrix；
  - 拓扑联邦自治（ADR-0193）：TopologyFederatedAutonomy；
  - 对象存储归档（ADR-0194）：ObjectStorageArchive；
  - 跨链互操作（ADR-0195）：CrossChainAnchor / CrossChainVerifier；
  - Spot 实时竞价（ADR-0196）：SpotBidEngine；
  - 学习型加固（ADR-0197）：LearnedHardener；
  - 在线 Pareto + v2.3（ADR-0198）：OnlineParetoRebalancer +
    release.yml；
  - 测试：新增 482 项；全量回归 **7360/7360 全绿**（+6 门控跳过）。
- Phase 41 真实集成收敛与生产加固（v2.4.0）：
  - 门禁收敛 v7（ADR-0199）：Phase41ProductionGateTest + EdgeMatrix；
  - 真实 S3 接入（ADR-0200）：S3ObjectStorage（fallback）；
  - Spot 真实数据源（ADR-0201）：SpotMarketDataSource；
  - 密钥轮换（ADR-0202）：KeyRotationManager（TD-068 关闭）；
  - 对象生命周期联动（ADR-0203）：ObjectLifecycleManager；
  - 生产级 LSM（ADR-0204）：LeveledCompactionPlanner +
    ImmutableMemTableRotator；
  - PD 等价调度 + v2.4（ADR-0205）：Placement/Rebalance/Quota
    Scheduler + release.yml；
  - 测试：新增 495 项；全量回归 **7855/7855 全绿**（+6 门控跳过）。
- Phase 42 执行收敛与事务深度（v2.5.0）：
  - 门禁收敛 v8（ADR-0206）：Phase42ProductionGateTest + EdgeMatrix；
  - Leveled 执行（ADR-0207）：LeveledCompactionExecutor；
  - 悲观事务（ADR-0208）：PessimisticTransaction；
  - Async Commit + resolved-ts（ADR-0209）：AsyncCommitCoordinator +
    ResolvedTimestampService；
  - Coprocessor 下推（ADR-0210）：CoprocessorRequest/Executor；
  - 自治调度 + 拓扑发现（ADR-0211）：AutonomousPdScheduler +
    TopologyDiscovery；
  - v2.5 冻结（ADR-0212）：release.yml + Phase42BenchmarkTest；
  - 测试：新增 502 项；全量回归 **8357/8357 全绿**（+6 门控跳过）。
- Phase 43 全球规模与生产基线收敛（v2.6.0）：
  - 门禁收敛 v9（ADR-0213）：GateConvergenceV9 收敛表注册表 +
    GateConvergenceV9Test；
  - 跨区一阶段提交（ADR-0214，TD-079 关闭方向）：CrossRegionOnePhaseCommit
    （主副本资格 → 一阶段 / 回退 2PC）；
  - Coprocessor 多算子联合下推（ADR-0215，TD-080 关闭方向）：
    CompoundCoprocessorRequest + executeCompound（FILTER → PROJECT →
    AGGREGATE）；
  - TSO 集群化（ADR-0216）：TsoService（批量分配 + 单调 + 恢复不回退，
    恢复推进分配游标越过水位）；
  - 自治 PD 与全球自治联动（ADR-0217）：GlobalAutonomyPdIntegration
    （拓扑变化 → 计划 → 政策/地域/AZ 护栏 → 回滚 + 审计）；
  - 生产基准 + 真实凭据（ADR-0218）：Phase43ProductionBaselineTest
    （A/B/C 三级 + TiKV 对比口径）+ CredentialProbe（S3/Spot 三模式 +
    降级登记，TD-076 关闭方向）；
  - v2.6 冻结（ADR-0219）：release.yml v2.6.0 标签 +
    Phase43BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥510 项；全量回归 **≥8867 全绿**（+6 门控跳过）。
- Phase 44 真实执行门禁闭环与全球规模最终化（v2.7.0）：
  - 门禁收敛 v10（ADR-0220）：GateConvergenceV10 收敛表注册表 +
    GateConvergenceV10Test；
  - 全局一阶段规模化（ADR-0221，TD-079 规模化）：
    GlobalOnePhaseCommit（3 地/5 地 + 回退 2PC + resolved-ts 联动）；
  - 全算子联合下推（ADR-0222，TD-080 规模化）：JOIN / GROUP_BY /
    ORDER_BY / LIMIT 固定链顺序；
  - TSO 跨地域容灾（ADR-0223）：TsoDisasterRecovery（主备 + 切换 +
    恢复不回退）；
  - 自治 PD 全自动（ADR-0224）：AutonomousPdFullAutomation（风险分级 +
    自动执行 + 审批队列 + 人工熔断）；
  - TiKV 对比基线 + 真实凭据 v2（ADR-0225）：Phase44ProductionBaselineTest
    （A/B/C/D 四级）+ CredentialProbe.realHttpProber（TD-076 关闭方向）；
  - v2.7 冻结（ADR-0226）：release.yml v2.7.0 标签 +
    Phase44BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥520 项；全量回归 **≥9412 全绿**（+6 门控跳过）。
- Phase 45 真实 Runner 闭环 v11 与多云全球一致性（v2.8.0）：
  - 门禁收敛 v11（ADR-0227）：GateConvergenceV11 收敛表注册表 +
    GateConvergenceV11Test；
  - 跨云全局一阶段（ADR-0228）：MultiCloudOnePhaseCommit（多数云仲裁 +
    回退 2PC + resolved-ts 联动）；
  - 多表 JOIN / 窗口函数下推（ADR-0229）：joinTables 多表连接 +
    ROW_NUMBER/RANK + PushdownCostModel；
  - TSO 全球统一时钟（ADR-0230）：GlobalTsoClock（GPS/原子钟/NTP
    混合授时 + 中位数校准 + 单调 + 恢复不回退）；
  - 自治 PD 无人值守（ADR-0231）：AutonomousPdUnattended（EWMA
    自校准 + 合规报告 + 熔断）；
  - TiKV 跨机对比基线 + 真实凭据 v3（ADR-0232）：
    Phase45ProductionBaselineTest（跨机口径）+ probeAuthenticated
    （认证握手，TD-076 剩余项）；
  - v2.8 冻结（ADR-0233）：release.yml v2.8.0 标签 +
    Phase45BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥530 项；全量回归 **≥9942 全绿**（+6 门控跳过）。
- Phase 46 真实 Runner 门禁闭环与全球一致性最终化（v2.9.0）：
  - 门禁收敛 v12（ADR-0234）：GateConvergenceV12 收敛表注册表 +
    GateConvergenceV12Test；
  - 跨云一阶段规模化（ADR-0235）：MultiCloudOnePhaseScaleOut
    （云 × 区混合拓扑 + 分层仲裁 + 回退 2PC）；
  - 窗口函数全族 / 动态下推（ADR-0236）：LAG/LEAD/SUM/COUNT/AVG OVER +
    DynamicPushdownPlanner（EWMA 运行时决策）；
  - TSO 跨云授时仲裁 + 防时钟回拨（ADR-0237）：CrossCloudTsoArbitration
    （多数云共识 + 回拨窗口冻结 + RollbackEvent 告警）；
  - 自治无人值守全自动合规证明（ADR-0238）：AutonomousComplianceAuditor
    （审计链 + SHA-256 签名 + 外部审计接口）；
  - TiKV 跨机基准定期回归 + 真实凭据 v4（ADR-0239）：
    Phase46ProductionBaselineTest（趋势/快照）+ probeWithPermission
    （可达性 + 认证 + 权限，TD-076 剩余项）；
  - v2.9 冻结（ADR-0240）：release.yml v2.9.0 标签 +
    Phase46BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥540 项；全量回归 **≥10491 全绿**（+6 门控跳过）。
- Phase 47 真实 Runner 闭环归档与全球一致性 GA（v3.0.0）：
  - 门禁收敛 v13 + 执行归档（ADR-0241）：GateConvergenceV13 +
    RunnerExecutionArchive + GateConvergenceV13Test；
  - 跨云一阶段全球统一仲裁（ADR-0242）：GlobalUnifiedOnePhaseArbitration
    （任意拓扑自动发现 + 拓扑版本幂等）；
  - RL 动态下推（ADR-0243）：ReinforcementPushdownAgent（Q 学习 +
    epsilon-greedy + clamp）；
  - TSO 量子/卫星授时原型（ADR-0244）：QuantumSatelliteTimeSource
    （QUANTUM/SATELLITE/HYBRID + 传播延迟校正 + 防回拨）；
  - 监管级合规证书（ADR-0245）：RegulatoryComplianceCertificate
    （时间戳证书 + 密钥轮换 + 外部验证）；
  - TiKV 跨机回归告警 + 真实凭据 v5（ADR-0246）：
    Phase47ProductionBaselineTest（快照/趋势/阈值）+ probeWithQuota
    （可达性 + 认证 + 权限 + 配额，TD-076 剩余项）；
  - v3.0 冻结（ADR-0247）：release.yml v3.0.0 标签 +
    Phase47BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥550 项；全量回归 **≥11053 全绿**（+6 门控跳过）。
- Phase 48 真实 Runner 门禁全量闭环与多组织联邦一致性（v3.1.0）：
  - 门禁收敛 v14 + 发布归档（ADR-0248）：GateConvergenceV14 +
    ReleaseRecordArchive + GateConvergenceV14Test；
  - 多组织联邦仲裁（ADR-0249）：MultiOrgFederationArbitration
    （cloud → organization 映射 + 组织级仲裁 + 回退 2PC）；
  - RL 多智能体下推（ADR-0250）：MultiAgentPushdownCoordinator
    （加权 Q 聚合 + 反馈闭环）；
  - TSO 量子/卫星硬件适配（ADR-0251）：QuantumSatelliteHardwareAdapter
    （HardwareClock 接口 + 模拟实现 + 故障降级）；
  - 监管法规自动映射 + 证据链（ADR-0252）：RegulatoryMappingEngine
    （条款 → 事件 → 证据链）；
  - TiKV 跨机回归闭环 + 真实凭据 v6（ADR-0253）：
    Phase48ProductionBaselineTest（自动重跑/趋势/告警）+
    probeWithLatency（可达性 + 认证 + 权限 + 配额 + 延迟，
    TD-076 剩余项）；
  - v3.1 冻结（ADR-0254）：release.yml v3.1.0 标签 +
    Phase48BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥560 项；全量回归 **≥11625 全绿**（+6 门控跳过）。
- Phase 49 真实 Runner 闭环归档与跨监管域联邦一致性（v3.2.0）：
  - 门禁收敛 v15 + 闭环归档（ADR-0255）：GateConvergenceV15
    （CLOSED / ENV_BLOCKED / REGISTERED_RELEASE 唯一终态）+
    RunnerClosureArchive（终态快照 + 趋势点 + 告警历史 + 报表）；
  - 跨监管域联邦仲裁（ADR-0256）：CrossRegulatoryFederationArbitration
    （cloud → domain 边界发现 + 域级多数仲裁 + 任一域不合格回退 2PC，
    与 MultiOrg/GlobalUnified/resolved-ts 联动）；
  - RL 多智能体联邦学习（ADR-0257）：FederatedPushdownLearning
    （FedAvg 聚合 + 梯度裁剪 + 噪声注入 + 语义一致性检查）；
  - 商用授时设备接入（ADR-0258）：CommercialTimeDeviceConnector
    （设备 SPI + 主备切换 + 单调防回拨 + 模拟回退）；
  - 监管法规库 + 差异报告（ADR-0259）：RegulatoryKnowledgeBase
    （版本化 + 条款差异 + 摘要校验 + 轮换 + 证书联动）；
  - TiKV 回归归档 + 真实凭据 v7（ADR-0260）：
    ProductionBaselineRegressionArchive（快照/趋势/告警/报表）+
    probeNetworkV7（可达性/认证/权限/配额/延迟/抖动 + 降级登记）；
  - v3.2 冻结（ADR-0261）：release.yml v3.2.0 标签 +
    Phase49BenchmarkTest/Baseline 接入；
  - 测试：新增 ≥570 项；全量回归 **≥12205 全绿**（+6 门控跳过）。
- Phase 50 工程基座与真实 Runner GA（v3.2.0 GA）：
  - 版本模型与制品对齐（ADR-0262）：pom ${revision} +
    flatten-maven-plugin + scripts/version-check.sh 一致性校验；
  - 结构化日志与脱敏（ADR-0263）：slf4j/logback + Redactor +
    OpsLogger（startup/shutdown/wal/migration/raft/txn/credential）；
  - 质量门禁（ADR-0264）：JaCoCo 报告 + coverage-check.sh 阈值 +
    SpotBugs + dependency:analyze + quality-gates.sh；
  - 门禁最终处置 v16（ADR-0265）：GateConvergenceV16 唯一终态
    （CLOSED / ENV_BLOCKED_FINAL / REGISTERED_RELEASE），取消滚动
    defer；
  - CI 执行与 GA 流水线（ADR-0266）：release.yml checksums 步骤 +
    Phase50BenchmarkTest/Baseline 接入；
  - JMH 基准（ADR-0267）：MemTable GET / WAL append / SSTable
    mmap 随机读 + benchmark-jmh.sh；
  - 完成度基线（ADR-0268）：ProductCompletenessBaseline（能力分层 +
    技术债终态 + 判定清单）；
  - 测试：新增 ≥420 项；全量回归 **≥12660 全绿**（+6 门控跳过）。
- Phase 51 Redis 命令族补齐（v3.3.0 RC）：
  - 字符串命令族（ADR-0269）：INCR/DECR/INCRBY/DECRBY/APPEND/
    STRLEN/GETSET/SETNX/SETEX/PSETEX/GETDEL/GETRANGE/SETRANGE，
    AtomicStringOps 段锁原子 + WAL-first 委托；
  - TTL 命令族（ADR-0270）：EXPIRE/PEXPIRE/EXPIREAT/PEXPIREAT/
    TTL/PTTL/PERSIST，复用 TTLManager；
  - 多键命令族（ADR-0271）：MGET/MSET/MSETNX + DEL/EXISTS 多键
    （重复键只计一次）；
  - 管理命令族（ADR-0272）：DBSIZE/FLUSHDB/FLUSHALL/SCAN（快照
    游标 + MATCH）/TYPE/CONFIG（白名单）/CLIENT/COMMAND；
  - RESP2 兼容矩阵（ADR-0273）：整数/nil/空串/错误文本/数组；
  - 网关路由与 CROSSSLOT（ADR-0274）：单键 MOVED + 多键同槽校验；
  - v3.3 冻结（ADR-0275）：release.yml v3.3.0 + Phase51 基准；
  - 测试：新增 ≥520 项；全量回归 **≥13190 全绿**（+6 门控跳过）。
- Phase 52 数据结构、RESP3 与 Pub/Sub（v3.4.0 RC）：
  - 类型化值编码（ADR-0276）：HASH/LIST/SET/ZSET 标签 + 序列化 +
    AtomicStringOps.update 段锁原子（TTL 保留 + null 删键）；
  - Hash 命令族（ADR-0277）：12 命令含 HINCRBY 原子；
  - List 命令族（ADR-0278）：10 命令含负数索引/裁剪/空删键；
  - Set 命令族（ADR-0279）：13 命令含集合运算与 STORE 变体；
  - ZSet 命令族（ADR-0280）：11 命令含分数排序/范围/ZINCRBY；
  - RESP3 协议演进（ADR-0281）：Map/Set/Double/BigNumber/Push +
    writeV3 + HELLO 3（RESP2 零影响）；
  - Pub/Sub（ADR-0282）：PubSubBroker 本地至少一次 + 模式订阅 +
    PubSubForwarder SPI + 5 命令；
  - v3.4 冻结：release.yml v3.4.0 + Phase52 基准；
  - 测试：新增 ≥560 项；全量回归 **≥13700 次测试执行全绿**
    （Surefire 口径，+6 门控跳过）。
- Phase 53 RESP3 接线、Pub/Sub 网络与事务（v3.5.0 RC）：
  - RESP3 连接级接线（ADR-0283）：ConnectionContext + 版本感知编码器，
    HELLO 3 按连接切换；HGETALL/SMEMBERS 按版本返回 Map/Set；
  - Pub/Sub 连接投递（ADR-0284）：ConnectionSubscriber 有界队列 +
    丢弃计数 + Push/数组编码；
  - 集群广播 RPC（ADR-0285）：RPC PUBSUB 帧（32/33）+ 环回抑制 +
    失败登记；
  - 高级命令（ADR-0286）：HSCAN/LINSERT/LMOVE/RPOPLPUSH/
    ZRANGEBYLEX/ZLEXCOUNT/ZREMRANGEBYLEX；
  - MULTI/EXEC（ADR-0287）：QUEUED 排队 + EXEC 结果数组 + DISCARD +
    WATCH（无版本守卫登记）；
  - 连接生命周期（ADR-0288）：断线退订 + 清队列 + 版本重置；
  - v3.5 冻结：release.yml v3.5.0 + Phase53 基准；
  - 测试：新增 ≥560 项；全量回归 **≥14140 次测试执行全绿**
    （Surefire 口径，+6 门控跳过）。
- Phase 54 事务加固、Stream 与生产验证（v3.6.0 RC）：
  - WATCH 版本守卫（ADR-0290）：versionOf + EXEC abort + UNWATCH；
  - EXEC 原子性与回滚（ADR-0291）：快照回滚 + ExecJournal；
  - Stream（ADR-0292）：STREAM 标签 5 + XADD/XREAD/XLEN/XRANGE/
    XTRIM；
  - 阻塞命令（ADR-0293）：BLPOP/BRPOP 秒级超时 + 条件通知；
  - 过期通知（ADR-0294）：keyspace 事件 + 开关；
  - SQL/向量（ADR-0295）：统一错误码 + EXPLAIN + HNSW 持久化；
  - v3.6 冻结：release.yml v3.6.0 + Phase54 基准；
  - 测试：新增 ≥600 项；全量回归 **≥14470 次测试执行全绿**
    （Surefire 口径，+6 门控跳过）。
- Phase 55 分布式正确性、消费组与文档产品化（v3.7.0 RC）：
  - 线性一致性验证（ADR-0297）：历史 + 线性化点 + 违例拒绝；
  - Raft 边角矩阵（ADR-0298）：选举/故障转移/追平/少数派；
  - 升级/备份演练（ADR-0299）：upgrade-drill / restore-drill；
  - Stream 消费组（ADR-0300）：XGROUP/XREADGROUP/XACK/XPENDING；
  - 事务日志持久化（ADR-0301）：PersistentExecJournal + CRC；
  - 文档产品化（ADR-0302）：quickstart/runbook/白皮书；
  - v3.7 冻结：release.yml v3.7.0 + Phase55 基准；
  - 测试：新增 ≥600 项；全量回归 **≥14730 次测试执行全绿**
    （Surefire 口径，+6 门控跳过）。
- Phase 56 GA 最终化与生产收口（v3.7.0 GA）：
  - GA 冻结与发布执行（ADR-0304）；
  - 真实 Runner 门禁最终复审与封板（ADR-0305，SEALED_GA）；
  - Jepsen 式 harness 外部化（ADR-0306）；
  - 消费组高级能力（ADR-0307，XCLAIM/XAUTOCLAIM + 死信）；
  - 多集群联邦一致性（ADR-0308）；
  - 运营收尾与 GA 基线（ADR-0309）；
  - 最终质量门禁（ADR-0310）；
  - 测试：新增 ≥500 项；全量回归 **≥14880 次测试执行全绿**
    （Surefire 口径，+6 门控跳过）。
- Phase 57 维护模式与 v4 规划：
  - 维护模式框架（ADR-0311）：hotfix/backport/补丁流水线；
  - 复审执行包（ADR-0312）：runner-review.sh + 证据模板；
  - v4 规划框架（ADR-0313）：路线图 + RFC 模板；
  - 年度复核（ADR-0314）；维护门禁（ADR-0315）；
  - 发布卫生（ADR-0316）；社区就绪（ADR-0317）；
  - 测试：新增 ≥300 项；全量回归 **≥14820 次测试执行全绿**
    （Surefire 口径，+6 门控跳过）。
- v3.7.1-rc 维护补丁：
  - fix(test)：WatchVersionGuardTest.versionBumpsOnWrite 改为真实
    versionOf 断言（原为空断言，维护期质量修复）；
  - docs(planning)：RFC-0001 v4 Multi-Model（Pending）+ ADR-0318；
  - 全量回归 0 failures。
- ADR-0006（RESP2）；依赖：Netty 4.1.115、AssertJ 3.26.3、exec 插件。
- Phase 2 内存引擎：StorageEngine SPI、64 段 SkipList MemTable、KeyValueEntry
  （版本 / tombstone / TTL / size）、跨段归并有序迭代器、MemoryManager
  （配额 + 淘汰回调接口）、TTLManager（惰性 + 主动混合过期）。
- `SET key value EX seconds | PX milliseconds` 支持。
- 存储测试套件（MemTable / StorageEngine / Delete / TTL / Iterator / 并发 /
  MemoryManager）与内存引擎基准（GET 10K/100K/1M，并发写 10/50/100 线程）。
- ADR-0007（SkipList）、ADR-0008（分段锁）、ADR-0009（TTL 混合策略）。
- Phase 3 热数据管理层：HotnessTracker / FrequencyCounter（LFU + 周期衰减）、
  LFUPolicy（快照索引 O(logN)）、ARCPolicy（T1/T2/B1/B2 + p 自适应原型）、
  EvictionManager、MigrationCallback、TrackingStorageEngine。
- 超内存配额触发淘汰：候选选择 → 迁移回调 → 物理移除；用户 DEL 保持 tombstone。
- 缓存测试套件（热度 / LFU / 衰减 / ARC / 淘汰 / 迁移 / 集成）与缓存基准。
- ADR-0010（热度跟踪）、ADR-0011（LFU 衰减）、ADR-0012（ARC 评估）。
- 迁移接口升级：`MigrationCallback` → `TierMigration`（SUCCESS / FAILED /
  RETRY），淘汰遵循"先迁移、后删除"（ADR-0013）。
- Phase 4 WAL 持久化层：WALManager / WALWriter / WALReader / LogSegment /
  SegmentManager / ChecksumValidator（CRC32C）/ RecoveryManager /
  CheckpointManager / WALStorageEngine。
- 写路径接入：WAL append（默认 EVERY_SEC）→ MemTable → ack；淘汰删除也落
  DELETE 记录；TTL 过期不落盘（由 PUT 推导）。
- 崩溃恢复：校验 → 重放 → 截断残尾；checkpoint（快照 + offset）加速；
  宕机期间过期的键不复活。
- WAL 测试套件（条目/校验/读写/轮转/恢复/崩溃三用例/检查点/集成）与
  WAL 基准（append 100K/1M、恢复 100K/1M）。
- ADR-0014（写策略）、ADR-0015（记录格式）、ADR-0016（崩溃恢复）。
- 基准口径修正：WAL append 指标标注为 buffered mode（非逐条 fsync），
  不等同 durable write throughput（Phase 4 评审）；技术债登记 TD-007/008。
- Phase 5 冷存储引擎：ColdStorageEngine（pending + 多表 + Manifest）、
  SSTableWriter / SSTableReader / Block / BlockIndex / BloomFilter /
  DiskIterator / CompactionManager / CompactionTask / FlushManager /
  ColdMigration。
- MemTable Flush（版本守卫）+ WAL checkpoint 接入；淘汰迁移写入冷层
  （pending → SSTable）。
- 冷存储测试套件（Bloom/SSTable/Flush/Compaction/Engine/迁移集成）与
  冷存储基准（写 100K/1M、随机 GET、FPR、合并）。
- ADR-0017（冷层策略）、ADR-0018（SSTable 格式）、ADR-0019（合并策略）。
- Phase 5 评审处置：SSTable 写吞吐改为 Peak/Average 双口径；登记 page cache
  影响与 cold-cache 基准计划（TD-009）；技术债 TD-010（pending 持久化）、
  TD-011（自动 Flush）、TD-012（leveled compaction）。
- Phase 6 自动调度：TieringController / WatermarkManager（70/85/95）/
  FlushScheduler（异步 + 去重 + 失败保留）/ MigrationScheduler +
  MigrationLog（持久化 + 启动恢复 + 幂等重放）/ BackPressureController /
  TierWorkerPool / StorageMetrics / TieringStorageEngine。
- EvictionManager 异步化：候选入队 → worker 写冷层 → WAL DELETE → 删内存；
  重试上限后 FAILED（内存保留）；CRITICAL 限写返回 -ERR。
- tiering 测试套件（水位/Flush/迁移队列/恢复/背压/控制器/集成）与
  tiering 基准（Flush、迁移 100K/1M、内存压力）。
- ADR-0020（调度模型）、ADR-0021（水位策略）、ADR-0022（迁移持久化）。
- Phase 6 评审处置：定位升级为「Redis 兼容 LSM 分层 KV 存储引擎」；登记
  TD-013（Immutable MemTable 轮转）、TD-014（迁移队列准入/批量/扩缩容）。
- Phase 7 并发优化：KeyShardExecutor / ShardRouter / ShardQueue / ShardWorker /
  ExecutionContext / ConcurrencyMetrics；CommandEngine.executeAsync +
  ResponseSequencer（RESP 保序）。
- MemTable 64 → 256 段；HotKeyDetector / AccessCounter / HotKeyPolicy /
  HotKeyReadCache / RequestCoalescer / HotKeyStorageEngine。
- 并发测试套件（路由/顺序/并行/读写/热点/合并/压力/异步保序）与并发基准
  （GET/SET/Mixed、热点 90%、分片对比）。
- ADR-0023（分片执行）、ADR-0024（MemTable 并发）、ADR-0025（热点缓解）。
- Phase 7 评审处置：定位升级为「高并发 Redis 协议兼容 LSM 冷热分层 KV
  存储引擎」；登记 TD-015（无锁读暂缓）、TD-016（Phase 9 三级基准）、
  TD-017（动态重分片）、TD-018（Hot Cache version check）。
- Phase 8 评审处置：能力矩阵 21 项确认；登记 TD-019（Phase 9 生产容量模型，
  停止 IO 微优化）；cold-cache 冷启动基准保持 TD-009。
- Phase 9 生产基准：三级基准套件（A/B/C）+ 管道 RESP 客户端；5 份报告
  （memory/server/production/capacity-model/deployment-profile）。
- 结论：A 级 GET 4.7M / SET 4.4M ops/s；B 级 pipeline64 峰值 218–231K
  （500K 目标未达，瓶颈=协议/调度）；C 级全链路 115–178K ops/s；
  Workload D 压力下内存受控、冷层落盘。
- ADR-0029（基准方法）、ADR-0030（容量模型）、ADR-0031（部署画像）。
- Phase 10 高级优化与生产化：响应批处理（ResponseBatcher/ResponseBuffer，
  batch=64 + 排空 flush）、回调式执行（去掉每请求 Future）、YAML 配置
  （TieringConfig + application.yaml）、MetricsRegistry + INFO 命令、
  ShutdownManager 优雅停机（stop accept → drain → WAL force + checkpoint）。
- 基准：Level B pipeline64×500 218–231K → 465K（>400K ✅）、pipeline128
  → 1.14M；Level C 154–326K 无回退。
- ADR-0032（响应批处理）、ADR-0033（内存模型）、ADR-0034（服务生命周期）。
- Phase 10 最终评审：确认 10 阶段路线图全部完成；定位为完整冷热分层存储
  系统（14 模块能力矩阵全 ✅）；最终评审归档 architecture-review。
- Phase 11 分布式集群：16384 hash slot 路由（HashSlotRouter /
  SlotTable / ShardGroup / ShardId / PartitionKey，CRC16/CCITT）、
  元数据服务（MetadataServer / ClusterMetadata / NodeRegistry /
  ShardRegistry / TopologyManager）、最小真实 Raft（RaftNode / RaftState /
  LogEntry / Term / VoteRequest/Response / AppendEntriesRequest/Response /
  LeaderElection / ReplicationManager：选举 + 心跳 + 日志复制 + commit/
  apply）、ReplicatedStorageEngine 复制适配器（写经 Raft 复制后 apply
  本地引擎，不改 MemTable/WAL/SSTable）、ClusterNode / ClusterClient。
- Phase 11 故障转移：leader 崩溃 → 新 leader 选举（≤310ms）；replica
  崩溃 → 半数存活继续服务；无多数派不提交；旧 leader 回归安全降级。
- Phase 11 测试：ShardingTest（10）/ MetadataTest（10）/ RaftTest（21）/
  FailoverTest（9）/ ClusterIntegrationTest（1，3 节点 SET → 复制 →
  杀 leader → 选举 → GET 正确），共 51 项新测试；全量回归
  288 次测试执行全绿（Surefire 口径）。
- Phase 11 基准（docs/benchmark/cluster-report.md）：单分片复制写
  154K ops/s（P99=0.027ms）、读 750K ops/s（P99=4μs）、路由开销
  ~23–36ns/op、复制滞后 ≤35ms、选举 124–310ms（目标 <5s ✅）。
- ADR-0035（哈希槽）、ADR-0036（Raft 元数据）、ADR-0037（Raft 复制）、
  ADR-0038（心跳 + 随机选举超时）。
- Phase 11 评审处置：登记 TD-022（Raft 日志持久化）、TD-023（TCP RPC
  传输）、TD-024（提交后立即补发 commitIndex 降低复制滞后）、TD-025
  （动态 slot 迁移）；技术债清单见 ROADMAP。
- Phase 11 外部评审归档（docs/review/phase11-cluster-review.md）：确认
  哈希槽 / 元数据 / Raft 修复 / 复制适配器设计正确；四项不足（Raft Log
  不持久化、Snapshot 缺失、进程内 RPC、Slot 迁移缺失）对应 TD-022/
  023/025 进入 Phase 12；元数据 Raft Cluster（etcd/PD 方向）纳入
  Phase 12 计划。
- Phase 12 分布式生产化：
  - RaftLog（FileRaftLog / LogSegment / RaftLogWriter / RaftLogReader /
    RaftLogRecovery：MAGIC/VERSION/TERM/INDEX/COMMAND_TYPE/DATA/CRC32C，
    SYNC/ASYNC/NONE，段滚动 + 尾部截断恢复）+ RaftPersistentState
    （term/votedFor/commitIndex 落盘，term 变更 force、commit 缓冲）；
  - Snapshot（SnapshotManager / SnapshotWriter / SnapshotReader /
    SnapshotMetadata：快照创建/加载/校验，RaftNode 超阈值自动压缩 +
    InstallSnapshot 追赶 + 重启"快照恢复 + 剩余日志重放"）；
  - Netty RPC（RpcServer / RpcClient / RpcCodec / RequestId /
    RaftMessageCodec：长度前缀帧 + 请求关联 + 超时 + 幂等重试 +
    连接复用；三类 Raft 消息）+ RaftTransport 抽象
    （LocalRaftTransport 测试回退 / NettyRaftTransport 生产）；
  - 复制优化（CommitNotifier 立即补发 commitIndex + ReplicationTracker /
    FollowerProgress：复制滞后 13–35ms → <1ms，目标 <5ms ✅）；
  - Slot 在线迁移（SlotMigrationManager / MigrationTask /
    MigrationCheckpoint / MigrationState：INIT→COPYING→VERIFYING→
    SWITCHING→DONE，checkpoint 持久化续传 + 源/目标 CRC 校验 + SlotTable
    原子切换 + 切换后清理源）；
  - StorageSnapshotCodec（存储引擎状态机快照编解码）。
- Phase 12 测试：RaftLog 21 / Snapshot 12 / RPC 19 / 迁移 11 /
  复制优化 5 / 快照集成 2 / TCP 集群集成 3（3 节点真实 TCP：
  SET→复制→杀 leader→选举→GET；重启恢复 term/commitIndex/数据；
  复制滞后 <100ms 断言）——新增约 73 项；全量回归最终统计见评审报告。
- Phase 12 基准（docs/benchmark/distributed-production-report.md）：
  RaftLog ASYNC append 102K ops/s（P99=27μs）、TCP 提交 1,359 ops/s
  （P50=0.65ms / P99=2.16ms）、复制滞后 0ms、RPC 9.3K ops/s
  （P50=100μs，单连接复用）、迁移 16.1MB/s + 断点续传 549ms/90K。
- ADR-0039（RaftLog 格式）、ADR-0040（快照策略）、ADR-0041（RPC 设计）、
  ADR-0042（复制滞后优化）、ADR-0043（Slot 迁移策略）。
- Phase 12 评审处置：TD-022~025 关闭；登记 TD-026（批量/并行复制）、
  TD-027（迁移单次迭代游标）、TD-028（RPC TLS/认证）、TD-029
  （元数据 Raft 化落地）。
- Phase 13 分布式优化：
  - Raft 批量/流水线复制：RaftReplicationConfig（maxBatchEntries /
    maxBatchBytes / flushInterval / maxInflight），异步批量发送 +
    group commit + inflight/lastSent 跟踪；日志镜像缓存消除持锁文件读；
  - 游标迁移：MigrationCursor（lastKey/lastVersion/checkpointOffset）、
    PAUSED 状态、`slot-{start}.cursor` CRC 游标文件、pause/resume/recover；
  - 安全 RPC：RpcSecurityConfig（TLS PEM 证书）+ RpcAuthInterceptor
    （Token 认证/过期 + AUTH/ERROR 帧）+ TokenBucket 限流（ERR RATE_LIMIT）；
    RpcClient 连接/重试全程非阻塞（修复事件循环阻塞导致的提交停滞）；
  - 元数据 Raft 化：MetadataRaftGroup / MetadataCodec / MetadataState
    （每副本独立状态机，修复共享状态交错问题）/ MetadataClient；
  - 跨机部署文档（docs/deployment/distributed-deployment.md）。
- Phase 13 测试：批量复制 15 / 迁移游标 15 / RPC 安全 19 / 元数据 Raft
  24 / 集成 5 / 基准 4 —— 新增 82 项；全量回归最终统计见评审报告。
- Phase 13 基准（docs/benchmark/phase13-report.md）：复制吞吐 9,220
  → 22,169 ops/s（目标 >5000 ✅）、迁移 216–245MB/s @1KB
  （目标 >100MB/s ✅）、RPC 安全开销 +50–70%、元数据故障转移
  115–290ms。
- ADR-0044（批量复制）、ADR-0045（游标迁移）、ADR-0046（RPC 安全）、
  ADR-0047（元数据 Raft）。
- Phase 13 评审处置：TD-026~029 关闭；登记 TD-030（MemTable 批量写）、
  TD-031（自适应 flush/异步客户端）、TD-032（token 签名轮换/mTLS）。
- Phase 14 生产加固：MemTable.applyBatch（批量写 + WAL 批量追加）、
  AdaptiveFlushController、ReplicationController + putAsync、HMAC-SHA256
  认证（防重放/轮换）+ mTLS、元数据 Raft 持久化（FileRaftLog +
  MetadataSnapshot）、跨机部署指南 + 故障注入测试（5/5）。
- Phase 14 测试：新增 101 项；基准：100B 迁移 18.3MB/s 与 Raft 37.3K
  ops/s 未达目标（已如实记录，TD-033/034），HMAC 开销≈0、元数据重启
  194ms。
- Phase 15 生产验证：
  - 流式迁移（ADR-0053）：StreamingMigrator 单次快照 + 跨批次持久
    scanner + MigrationStreamCursor（CRC/原地更新）+ 版本屏障 + 动态
    batch（100B→4096 / 1KB→1024 / 10KB→256）；修复每批重建 O(N)
    快照的隐藏 O(N²) 行为，100B 迁移 2.9 → 59.8 MB/s；
  - 全异步提案（ADR-0054）：RaftNode.proposeBatch（N 请求 → 单次
    AppendEntries）+ AsyncReplicationClient（有界队列 NORMAL/WARNING/
    CRITICAL 背压 + 内联批量 drain + leader 变更整批重试 ≤3）；
  - 证书生命周期（ADR-0055）：CertificateManager（加载/校验/过期/
    reload/原子轮换 + server/client supplier）+ CertificateWatcher
    （WatchService 监听 .crt/.key 变更）；
  - 混沌验证（ADR-0053~0056 支撑）：ChaosValidationTest 16 项（100ms
    延迟/5%/10% 丢包/follower/leader 分区/磁盘慢/leader 击杀/replica
    重启追平/混合故障/法定人数丢失），三轮稳定；发现并修复 Raft 缺陷
    ——冲突截断的未提交提案被同 index 新条目虚假完成
    （RaftNode.failPendingFromLocked + 回归测试）；
  - 集群可观测性（ADR-0056）：ClusterMetricsRegistry（raft_proposal_qps/
    raft_commit_latency/raft_replication_lag/migration_speed/
    migration_cursor/migration_remaining/certificate_expire_time）+
    ClusterInfo + `INFO CLUSTER`（node/role/term/leader/slot）；
  - INFO 命令扩展支持 `INFO [section]`（未知 section 返回错误）；
  - 测试：新增 98 项（迁移 19 / 异步 Raft 21 / 证书 15 / 混沌 16+1 /
    可观测性 15 / 基准 11）；全量回归 650 次测试执行全绿
    （Surefire 口径，Phase 1–15）；
  - 基准（docs/benchmark/phase15-production-validation-report.md）：
    迁移 100B 59.8 / 1KB 173.3 / 10KB 589.8 MB/s；Raft 1/64/256 写者
    129/259/331K ops/s（目标 100K/200K ✅），P99 0.009/3.071/9.824ms；
    混沌选举恢复 p50 155ms（目标 <5s ✅）；TLS 轮换 p50 13.5ms；
  - 未达标（如实记录）：100B/1KB 迁移未达 >100/>300 MB/s，瓶颈 = 写
    路径每条目 3 次数组拷贝（Mutation 构造/访问器 + KeyValueEntry），
    零拷贝批量写路径列入 Phase 16（TD-033）。
- Phase 16 Multi-Raft 架构演进：
  - Region 模型（ADR-0057）：Region（[startKey,endKey) + leader/peers +
    epoch + state）、RegionEpoch（confVer/version 从 1 起）、RegionManager
    （TreeMap 路由 + create/split/merge + tombstone 审计 + epoch guard +
    transferLeader）、StaleRegionEpochException；
  - Multi-Raft（ADR-0058）：MultiRaftNode（多 Raft 宿主）、RaftGroupManager
    （按 Region 创建/销毁组，含持久化组）、MultiRaftEndpoint（单端口共享
    RPC 端点 + [groupId] 前缀路由）、MultiRaftTransport（RaftTransport
    兼容，RaftNode API 零改动）；
  - 零拷贝批量写（ADR-0059）：RawMutation（所有权转移，不克隆）、
    KeyValueEntry record→class + owned 构造、MemTable.applyRawBatch
    （平面桶分组 + 单段单锁 + 版本按序分配）、SkipList.putAndGetOld
    （单次查找）、StreamingMigrator 切换零拷贝路径、全槽位迁移跳过
    slot 哈希、游标 advance 去克隆；
  - 放置控制（ADR-0060）：PlacementManager（distribution/balanceSkew/
    isBalanced/transferLeader），自动 rebalance 暂缓；
  - Region 可观测性：RegionMetricsRegistry（region_count/region_size/
    region_split_count/raft_group_count/leader_distribution/
    region_move_bytes）+ RegionInfo + `INFO REGIONS`；
  - 混沌验证：ChaosClusterTest 20 项（多 Region 延迟/丢包/分区/磁盘慢/
    双组击杀/重启追平/混合故障/epoch 保护）；
  - 缺陷修复：新 leader 以非空日志当选后不回填滞后 follower
    （心跳拒绝未回退 nextIndex → 修复 + 回归测试
    newLeaderBackfillsLaggingFollowerWithoutNewWrites）；
  - 跨机部署：ClusterMain（3 JVM 拓扑入口）+ deploy/Dockerfile +
    docker-compose.yml + chaos-netem.sh + 跨机指南；
  - 测试：新增 138 项（Region 34 / Multi-Raft 32 / Zero-Copy 21 /
    Chaos 21 / Placement+可观测性 23 / 基准 6）；
  - 全量回归 788/788 全绿（Phase 1–16）；
  - 基准（docs/benchmark/phase16-multiraft-report.md）：零拷贝迁移
    100B 82.7 / 1KB 223.1 / 10KB 631.0 MB/s；Multi-Raft 1/2/4 组
    110/222/404K ops/s（线性扩展 2.02×/3.68× ✅）；TCP 单端口多组
    P99 0.551ms；故障恢复 p50 183ms；
  - 未达标（如实记录）：100B/1KB 迁移未达 >100/>300 MB/s
    （82.7/223.1，剩余每条目固定开销 → Phase 17 并行迁移）。
- Phase 17 Region 生命周期与分布式存储完善：
  - Region Split（ADR-0061）：SplitController（PREPARE/SNAPSHOT/INSTALL/
    COMMIT/CLEANUP）+ SplitSnapshot（CRC/屏障）+ SplitWriteBuffer
    （窗口写不丢失）+ epoch+1 + 路由原子切换；
  - Region Merge（ADR-0062）：MergeController（PREPARE→LOCK→TRANSFER→
    UPDATE_META→TOMBSTONE），右→左零拷贝搬迁，失败状态可重置重试；
  - 并行迁移（ADR-0063）：RegionTransferManager + MigrationChunk +
    ChunkWorker + ChunkCheckpoint（CRC/retry/pause-resume）+
    MemTable.segmentIterator 按段分片；100B 209.1MB/s（>150 ✅）；
  - 真实 leader 交接（ADR-0064）：RaftNode.transferLeadership +
    TimeoutNow RPC（三类传输）+ receiveTimeoutNow 立即选举 +
    LeaderTransferManager；24ms（<500ms ✅）；
  - Redis Cluster Gateway：GET/SET/DEL/MGET/MSET/INFO/CLUSTER SLOTS +
    MOVED slot host:port；GET 3.68M / SET 1.67M ops/s；
  - 自动均衡（ADR-0065）：BalanceScheduler 检测 region/leader/disk/cpu
    压力生成 BalancePlan（epoch 保护，不自动执行危险迁移）；
  - 可观测性：RaftMetricsRegistry + MigrationMetricsRegistry +
    RegionMetricsRegistry.recordMerge + INFO RAFT / INFO MIGRATION；
  - 混沌：RegionChaosTest（分裂 10000 并发写无丢失、合并故障恢复、
    200ms 延迟 + 10% 丢包交接、Region 隔离、旧纪元拒绝）；
  - 测试：新增 159 项；全量回归 947/947 全绿（目标 ≥900 ✅）；
  - 基准（docs/benchmark/phase17-region-report.md）：Split 1M≈0.9s、
    Merge 1M≈0.7s、并行迁移 209.1MB/s、Transfer 24ms、Gateway 全达标。
- Phase 18 分布式生产集成：
  - 统一路由（ADR-0066）：RoutingTable（键范围+slot 区间+epoch+leader+
    raftGroup）+ RoutingCache（陈旧自刷新）+ RouteEpochGuard +
    MOVED/ASK/TRYAGAIN 统一；
  - 真实 TCP 网关（ADR-0068）：NettyClusterGateway + 批量 flush
    （GET 719K / SET 590K ops/s）+ CLUSTER SLOTS/NODES；
  - Split/Merge 与 Raft 联动（ADR-0067）：RegionRaftMigrationManager
    （子/合并组 + 路由原子切换 + 回滚/恢复幂等）；
  - 生产化迁移：ByteRateLimiter + MigrationScheduler + 迁移指标
    （remaining/error）；
  - 跨节点部署（ADR-0069）：docker-compose.cluster.yml +
    CrossMachineChaosTest（20 项）；
  - 可观测性（ADR-0070）：MetricsExporter（Prometheus）+
    ProductionInfo（INFO CLUSTER 聚合）；
  - 测试：新增 165 项；全量回归 1112/1112 全绿（目标 >1100 ✅）；
  - 基准（docs/benchmark/phase18-production-report.md）：Gateway
    719K/590K ops/s、迁移 209.1/986.0 MB/s、Split/Merge 1M ~0.9/~0.7s。
- Phase 19 MVCC 与事务引擎：
  - MVCC（ADR-0071）：MvccKey/MvccEntry/MvccStorageEngine（内存版本索引
    + 启动重建）+ SnapshotReader（commitTS <= readTS）；
  - 时间戳（ADR-0072）：TimestampOracle + HybridLogicalClock（回拨安全）；
  - 事务（ADR-0073）：Percolator 2PC + Transaction/TransactionManager/
    Coordinator（参与者键归属 + 部分 prewrite 回滚）+ TxnJournal（Raft）；
  - 锁/冲突（ADR-0074）：LockTable + ConflictDetector + 三类异常；
  - 恢复（ADR-0076）：超时回滚/primary 补完/无永久锁；GC（ADR-0075）：
    SafePoint + 保留最新；
  - 指标：INFO TRANSACTION + Prometheus（txn_* / mvcc_*）；
  - 一致性修复（ADR-0077）：空心跳 commitIndex 上界 = 已校验前缀，
    修复旧 leader 未提交冲突条目被心跳虚假提交的共识缺陷；
  - 测试：新增 227 项；全量回归 1339/1339 全绿（目标 >1290 ✅）；
  - 基准（docs/benchmark/phase19-mvcc-report.md）：GET 3.1–4.7M ops/s、
    单区事务 70.8–204.6K txn/s、冲突 2.1–7.6M ops/s、GC 19–29MB/s
    （未达 100，TD-041 如实登记）。
- Phase 20 事务生产化与存储优化：
  - 批量 GC（ADR-0078）：BatchGcExecutor（索引规划 + 分段批量物理删除 +
    并行 worker + gc.batch.size/worker.count/max.memory 配置），
    107–285MB/s（>100 ✅，TD-041 关闭）；
  - 网关自动事务（ADR-0079）：GET 快照读 / SET/DEL 单键事务 /
    MGET 一致快照 / MSET 跨 shard 2PC，RESP 不变（TD-042 关闭）；
  - 持久化 MVCC 索引（ADR-0080）：Writer/Reader/Snapshot + 增量重建；
  - 事务日志（ADR-0081）：PersistentTxnJournal（本地落盘 + Raft 提案
    重试）+ TxnRecoveryReplay（COMMIT 补完 / ROLLBACK 清理 / 幂等）；
  - 锁过期修复：LockRecord 改用墙上时钟，修复 HLC 尺度错配；
  - 可观测性：INFO TRANSACTION/MVCC + Prometheus（txn_abort/recovery、
    mvcc_versions/gc_deleted、redis_txn_latency）；
  - 测试：新增 181 项；全量回归 1523/1523 全绿；
  - 基准（docs/benchmark/phase20-report.md）：GC 107–285MB/s、
    网关 GET 2.0–6.9M / SET 141–389K ops/s、单区事务 324–651K txn/s、
    跨区 62–158K txn/s、恢复 1–4ms，全部达标；
  - 跨机验证（ADR-0082）：Docker daemon 可用；容器内 Maven 网络受限，
    跨机 tc netem 未执行，登记 TD-040/TD-043，本地混沌 30 项兜底。
- Phase 21 分布式事务网络化与云生产：
  - 分布式事务路由（ADR-0083）：DistributedTxnRouter / RegionTxnClient /
    TxnParticipantClient，PREWRITE/COMMIT/ROLLBACK/HEARTBEAT 复用
    MultiRaftEndpoint 单端口 RPC；TransactionParticipant 幂等状态机；
  - 事务元数据 Raft（ADR-0084）：TransactionMetadataService +
    TxnMetadataRaftGroup，Coordinator 崩溃恢复续跑；
  - MVCC 在线压缩（ADR-0085）：MvccCompactor（SafePoint 合并 + 原子索引文件）；
  - 真实跨机混沌（ADR-0086）：Docker 三节点 + tc netem（100ms/5%/2%）
    + 分区 + kill -9，全部存活恢复；修复容器构建三缺陷
    （netty classifier / Main-Class / fat jar）；
  - 可观测性：txn_prepare/network_retry/lock_wait/region_count/recovery_time、
    mvcc_compaction_*；
  - 测试：新增 202 项；全量回归 1725/1725 全绿；
  - 基准（docs/benchmark/phase21-report.md）：单区 58.7–116.4K、
    多区 88.1–110.7K txn/s、恢复 0–0ms、leader 恢复 156–276ms。
- Phase 22 事务可靠性与生产运行时：
  - 决策排序（ADR-0087）：decisionIndex + Raft-first，恢复补完 COMMITTED；
  - 生命周期（ADR-0088）：TTL/心跳/超时自动 abort（txn.ttl-seconds）；
  - 锁解析（ADR-0089）：LockResolver + TxnStatusCache；
  - 运行时（ADR-0090）：TCP 端到端 + participant 重启恢复；
  - 指标：txn_expired/long_running/abort_reason/lock_total/resolve_total；
  - 测试：新增 124 项；全量回归 1849/1849 全绿；
  - 基准（docs/benchmark/phase22-report.md）：SET 128–150K、
    GET 3.9–25M、跨区 33.6–59.7K、恢复 0–15ms、锁解析 50–129ms。
- Phase 23 事务运行时最终化：
  - runtime 角色（gateway/coordinator/participant/metadata）+
    docker-compose.transaction.yml（ADR-0093）；
  - 生命周期持久化（ADR-0091）：TxnLifecycleRecord + MetadataRaft；
  - LockResolver RPC（ADR-0092）：CHECK/RESOLVE/HEARTBEAT；
  - 磁盘混沌（ADR-0094）：disk full/readonly/slow 零提交丢失；
  - 测试：新增 158 项；全量回归 2007/2007 全绿；
  - 生产配置冻结：docs/deployment/production-runtime.md。
- Phase 9 评审处置：确认瓶颈分层（A 4.7M → B 230K → C 150K，瓶颈=协议/调度）；
  登记 TD-020（request→response 对象数优化）与 TD-021（JFR 验收指标）。
- Phase 8 IO 优化：MmapSSTableReader（零拷贝块读）+ FileChannel baseline、
  MemoryPool（DirectBuffer 大小类池 / BufferArena / BufferRecycler /
  AllocationTracker）、BlockCache（LRU + 池化缓冲 + invalidate/clear）、
  IOStatistics；ColdStorageEngine 默认 mmap + cache。
- IO 测试套件（mmap/baseline/cache/pool/恢复）与 IO 基准（mmap vs
  FileChannel、缓存冷热混合、内存/GC 概况）。
- ADR-0026（SSTable IO 策略）、ADR-0027（Off-Heap 策略）、
  ADR-0028（Block Cache 策略）。

### Changed

- 目录结构与标准框架对齐；ADR-0002 更名为 ADR-0002-storage-engine.md；
  architecture.md 拆分为 overview + 三个分主题架构文档。
- src/main 骨架目录统一为 Maven 标准布局 `src/main/java/io/tieringkv`
  （TD-004 关闭）。
- 修复：Netty 管道顺序（Encoder 位于 pipeline 最前，符合出站事件方向）；
  ByteProcessor 扫描语义修正。
- 根据 Phase 1 评审修正定位措辞：README 明确为「RESP 兼容 KV Server 基础层」，
  性能与分层能力列为演进目标；评审意见归档至
  docs/review/architecture-review.md。
- Command 层迁移至 StorageEngine；移除 KVStore / InMemoryKVStore（Phase 1
  占位实现，由 MemTable 取代）。
- surefire 测试堆配置 `-Xmx1g`（支持 1M 数据集基准）。
- 基准报告标注口径：存储层 GET baseline（P99≈2.5μs）与网络端到端
  （P99≈0.19ms）分离，避免口径混淆（Phase 2 技术评审）。

## [0.1.0] - 2026-08-09

### Added

- 初始化 Git 仓库（main + develop 分支）与完整目录骨架。
- 新增 README.md、ROADMAP.md、CHANGELOG.md、.gitignore。
- 新增 Maven 构建骨架（Java 17、JUnit 5），`mvn test` 可验证。
- 新增 ADR-0001（项目总体架构）、ADR-0002（存储引擎策略）、ADR-0003（并发模型）。
