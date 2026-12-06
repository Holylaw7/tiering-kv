# ADR-0381：Wave 5A — Helm 生产全参数补齐、Operator 留存接线与真实 `kind` Helm E2E 门禁

- **状态**：Accepted（2026-12-06）
- **关联分支**：`feat/w5-a1-helm-prod-parity`（Wave 5A-1）、`feat/w5-a2-helm-kind-e2e`（Wave 5A-2）
- **目标版本**：`v6.6.0`（阶段 A + 阶段 B 统一发布）

---

## 1. 背景与问题

截至 `v6.5.2`，Tiering-KV 的内核、控制面、前端、Operator 与 Docker Compose HA 均已通过全栈自检与压测闭环，但在 Kubernetes Helm Chart 交付侧仍存在两类显著缺口：

1. **Helm 生产断层（自检 `P1-34`）与 Wave 4 能力未透出**：
   - `console-server-deployment.yaml` 在 `backup.storageType: local` 下始终挂载 `emptyDir: {}`，Pod 重启即丢失全部逻辑备份，且多副本 HA 间备份不可见；
   - `console-server-deployment.yaml` 引用 `existingSecret` 的 `admin-password` / `encryption-key` 缺少 `optional: true`，外部 Secret 省略非必填键时 Pod 无法启动（`CreateContainerConfigError`）；
   - `tieringKv.cluster.pdbMinAvailable` 未被任何模板消费，`mode: cluster` 忽略 `tieringKv.persistence.enabled: false`；
   - Helm 缺失 Wave 4 全量能力的一等配置入口：K3（WAL/Snapshot S3 归档与 PITR 凭据）、K2-a（`tieringKv.transport`）、S5（JWT 短缓存）、U1-b（SSE 参数）、U2（联邦扇出超时与允许 CIDR）、HikariCP/定时线程池及 `rewriteBatchedStatements=true`；
   - Operator CRD 字段 `spec.backupRetentionHours` 未接入 `CronJob`/`Job` 留存 TTL；
   - `scripts/version-check.sh` 仅检查 4 份文档且用正则 `grep -q`，未覆盖 Helm/K8s/前后端版本声明。
2. **缺少真实 `kind` Helm 实装验证**：CI 此前仅运行 `helm lint` + `helm template` 静态检查，未在真实 Kubernetes 集群中执行 `helm install -> 冒烟 -> helm upgrade -> helm uninstall`。

---

## 2. 关键架构决策

### 2.1 `consoleServer.backup` 持久化矩阵与防闲置 PVC 守卫
| 场景 | 模板行为 | 说明 |
| :--- | :--- | :--- |
| 单副本 + `storageType=local` + `persistence.enabled=true`（默认） | 渲染 PVC 并挂载至 `backup.dir` | 生产默认持久化，重启不丢备份 |
| 单副本 + `storageType=local` + `persistence.enabled=false` | 不建 PVC，回退 `emptyDir` | 适配轻量 `kind`/本地沙箱 |
| 单副本 + `storageType=local` + `existingClaim` 非空 | 不建新 PVC，直接挂载既有 PVC | 复用运维预置存储卷 |
| 多副本（`replicaCount >= 2`）+ `storageType=local` + 无 `existingClaim` | **模板 `fail` 硬阻断** | 杜绝多副本孤岛 `emptyDir`/RWO 误配 |
| `storageType=s3`（无论 `persistence.enabled` 默认是否为 `true`） | **绝不创建闲置 PVC**，挂载 `emptyDir` 仅作临时路径 | PVC 渲染条件严格锁死为 `storageType == "local" && persistence.enabled && !existingClaim` |

### 2.2 `existingSecret` 可选键与集群模式 PDB/存储一致化
- `CONSOLE_ADMIN_PASSWORD` 的 `secretKeyRef` 设 `optional: true`（初始化后运维可移除明文初始口令）；
- `CONSOLE_ENCRYPTION_KEY` 的 `secretKeyRef` 在 `requireEncryptionInProd=false` 时设 `optional: true`，在 `requireEncryptionInProd=true` 时设 `optional: false`（与 `ProductionConfigGuard` 双向 Fail-Closed）；
- 新增 `tiering-kv-pdb.yaml` 在 `mode=cluster` 下为 `meta` 和 `storage` 渲染 `PodDisruptionBudget` 消费 `tieringKv.cluster.pdbMinAvailable`；
- `mode=cluster` 下 `meta` 与 `storage` StatefulSet 同样遵守 `tieringKv.persistence.enabled: false`（自动退化为 `emptyDir`）。

### 2.3 Wave 4 一等 Helm 参数与 Operator `spec.backupRetentionHours` 接线
- 数据面：`tieringKv.transport`（默认保守 `auto`，显式可切 `io_uring`/`epoll`/`nio`，通过 `_helpers.tpl` 自动拼入 `JAVA_OPTS`）；`tieringKv.config.wal.*`（`shards`/`ioMode`/`preallocate`/`batchMaxEntries`/`archive.*`）与独立 `tiering-kv-archive-secret.yaml`；
- 控制面：透出 `security.jwtCache.*`、`stream.*`、`kubernetes.fanoutTimeoutMs`/`allowedApiCidrs`、`database.maxPoolSize`/`schedulingPoolSize`，并在 `_helpers.tpl` 为 `CONSOLE_DB_URL` 自动补齐 `rewriteBatchedStatements=true`；
- Operator：`K8sActionApplier` 将 `spec.backupRetentionHours` 映射至备份 `CronJob`/`Job` 的 `ttlSecondsAfterFinished`（默认 `86400s`，正值按 `hours * 3600` 裁剪到 `[60, Integer.MAX_VALUE]`），并纳入 `isCronJobInSync` 幂等比对，确保留存时长修改即时收敛且稳态 0 `edit()`。

### 2.4 `Wave 5A-2` 真实 `kind` Helm E2E 门禁与 `NetworkPolicy` 边界透明披露
- 新增 `scripts/helm-kind-e2e.sh` 与 CI 独立并行 job `helm-kind-e2e`，在真实 `kind` 集群中完成 `helm install`（启用 `prod` profile + `readOnlyRootFilesystem: true` + `networkPolicy.enabled=true`）→ 数据面 RESP/BGSAVE + 控制面登录/SSE 实测 → `helm upgrade --wait` → `helm uninstall`。
- **关于 `NetworkPolicy` 的诚实边界声明**：`kind` 默认 CNI（`kindnet`）会校验并接纳 `networking.k8s.io/v1` `NetworkPolicy` 对象，但**不会在内核数据面实际执行 L3/L4 阻断**。因此 `helm-kind-e2e` 验证的是清单合法性、Schema 兼容与正常业务可达性，而防火墙规则的精确 CIDR/端口隔离约束仍由 `helm-and-observability-lint` 静态策略断言与生产支持 NetworkPolicy 的 CNI（Cilium/Calico）共同保障，绝不将 `kind` 运行结果误宣称为“已实测三层防火墙拦截”。
- **首次真实 `kind` 实装即捕获 3 项静态检查盲区**：
  1. Go `text/template` 将 YAML 整数 `>= 1000000` 解码为 `float64`，直接 `| quote` 会输出科学计数法（如 `CONSOLE_STREAM_EMITTER_TIMEOUT_MS="1.8e+06"`），导致 Spring Boot `Long` 属性绑定直接崩溃；全部整数模板插值已统一收口为 `| int64` / `| int64 | quote`，并在 `helm-and-observability-lint` 加入防科学计数法回归断言；
  2. `tiering-kv` StatefulSet 在 `readOnlyRootFilesystem: true` 下缺少可写 `/app/logs` `emptyDir` 挂载导致 Logback `RollingFileAppender` 启动报错，已为单机与集群 4 类容器统一补齐 `/app/logs` `emptyDir`；
  3. 生产禁用 springdoc 后访问 `/v3/api-docs` 触发 `NoResourceFoundException` 被 `GlobalExceptionHandler` 兜底误报 `HTTP 500` 及错误堆栈，已在 `GlobalExceptionHandler` 显式映射为干净 `HTTP 404`（`40400`）。
