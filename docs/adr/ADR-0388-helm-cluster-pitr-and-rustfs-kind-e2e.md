# ADR-0388: Helm 分布式集群 PITR 一等配置、单一权威 TSO 路由与真实 RustFS `kind` E2E 闭环

- 状态：Accepted（Wave 7C / `v6.8.0`）
- 关联：`ADR-0386`（全局 Safe-TS 一致快照与 S3 清单原子提交）、`ADR-0387`（Per-Region Commit Log 归档与两阶段离线 PITR 恢复）、`ADR-0384`（Helm 分布式 `mode=cluster` `kind` E2E）

## 背景

Wave 7A 与 Wave 7B 已在 `tiering-cluster` 运行时打通了全局单调持久化 TSO、Safe-TS 一致快照、`RegionCommitLog` / `MetadataDecisionArchiver` 连续归档以及 `ClusterPitrRestorer` 两阶段离线洁净恢复。但在 Kubernetes / Helm 生产交付面仍存在 3 处落地缺口：

1. **多副本 Metadata 下的 TSO 分叉风险**：`tiering-kv-statefulset.yaml` 此前仅向 Gateway 注入无头服务 `METADATA_SERVICE=<full>-meta`，多副本 Metadata 轮询解析可能导致不同 Gateway 从不同 Metadata 副本申请 TSO，破坏单调授时权威性。
2. **Helm Chart 缺少集群级 PITR 一等配置与 Fail-Closed 校验**：`tieringKv.config.wal.archive.*` 仅作用于 `mode=standalone`；`mode=cluster` 下尚未向 `meta` / `storage` / `gateway` 统一注入 `TIERING_CLUSTER_PITR_*` 环境变量与 S3 凭据 Secret。
3. **缺少真实对象存储（RustFS）+ 真实 K8s 灾难恢复 Job 的端到端证伪**：仅靠 JVM 内 `LocalFilesystemArchiveStore` 无法证伪真实 AWS SigV4 HTTP/1.1 通信、K8s PVC 权限（`10001:10001` + ext4 `lost+found`）与跨 Pod 停机恢复闭环。

## 决策

### 1. 单一权威 TSO 路由（`tieringKv.cluster.tsoNode`）

- 在 `values.yaml` 新增 `tieringKv.cluster.tsoNode`（默认 `""`），模板辅助函数 `tiering-kv.clusterTsoNode` 缺省锁定为 `<fullname>-meta-0.<fullname>-meta`，并通过 `TSO_NODE` / `TSO_PORT` 注入 Gateway 容器与 `start.sh`（`--tso-node` / `--tso-port`），确保所有 Gateway 副本共享唯一持久化单调 TSO 权威节点。

### 2. Helm `mode=cluster` 一等 PITR 配置与 Fail-Closed 门禁

- 在 `values.yaml` 新增 `tieringKv.cluster.pitr.*`（`enabled`、`clusterId`、`backend`、`localDir`、`timeoutSeconds`、`s3.*` 含 `endpoint` / `region` / `bucket` / `prefix` / `pathStyle` / `autoCreateBucket` / `existingSecret` / `accessKey` / `secretKey`）。
- 新增模板校验 `tiering-kv.validateClusterPitr`（在 `tiering-kv-statefulset.yaml` 顶层强触发）：
  - `mode=cluster && pitr.enabled && backend=s3` 时，缺失 `s3.endpoint`、`s3.bucket`，或 `existingSecret` 与 (`accessKey` + `secretKey`) 同时缺失时直接 `fail` 硬阻断；
  - `backend=local` 缺失 `localDir` 或传入不支持的 `backend` 同样直接 `fail` 阻断。
- 新增 `templates/tiering-kv-cluster-pitr-secret.yaml`（仅在未指定 `existingSecret` 时渲染），并通过共享片段 `tiering-kv.clusterPitrEnv` 统一注入 `meta`、`storage`、`gateway` 三个工作负载，凭据全程通过 `secretKeyRef` 引用，绝不落入 ConfigMap。

### 3. 真实 RustFS + `kind` 跨 Region 灾难恢复 E2E 门禁（`helm-cluster-pitr-kind-e2e`）

- 新增脚本 `scripts/helm-cluster-pitr-kind-e2e.sh` 并在 `.github/workflows/transaction-e2e.yml` 注册并行 CI Job `helm-cluster-pitr-kind-e2e`：
  1. 在 `kind` 集群部署真实 `rustfs/rustfs:latest` S3 服务（标准 AWS SigV4 Path-Style，复用仓库 `docker-compose-s3-e2e` 统一技术栈）；
  2. 以真实 PVC（`persistence.enabled=true`）、Gateway TLS + AUTH、`existingSecret` S3 凭据安装 `mode=cluster`（`meta=1, storage=2, gateway=1`）；
  3. 写入跨 Region Batch 1（含跨 Region `MSET`）→ 执行 `BGSAVE` → 直接以 AWS SigV4 查询真实 RustFS 桶验证 `cluster-manifest.json` 与 `r1`/`r2` `checkpoint.snap` 已原子落桶；
  4. 写入 Batch 2 增量与覆写 → 执行 `CLUSTER.PITR.FLUSH` → 调用 `CLUSTER.TSO` 锁定灾前精确时间戳 `T_good` → 核验 `.clog` 与 `.mlog` 对象已真实落桶；
  5. 注入灾难（批量 `DEL` + 覆写 `"CORRUPTED"` + 写入灾后毒键 `"disaster:*"` + 再次 `FLUSH`），确认活集群已被破坏；
  6. 缩容 `gateway=0` 与 `storage=0`，挂载两块真实 Storage PVC 启动非 root（`10001:10001`）K8s Restore `Job` 运行 `ClusterPitrRestoreCli` 仅从 RustFS S3 拉取基线快照 + 增量日志恢复至 `T_good`；
  7. 恢复 `storage=2` 与 `gateway=1`，通过 TLS + AUTH 逐键核验 100% 灾前精确状态（误删键全部复活、脏覆盖全部回滚、灾后毒键全部消失、`DBSIZE` 完全一致），并验证恢复后新写正常与干净 `helm uninstall`。
