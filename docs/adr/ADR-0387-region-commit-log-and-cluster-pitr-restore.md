# ADR-0387: Per-Region Commit Log 连续归档、Metadata 决策归档与离线两阶段跨 Region PITR 恢复

- 状态：Accepted（Wave 7B / `v6.8.0`）
- 关联：`ADR-0386`（全局 Safe-TS 一致快照与 S3 清单原子提交）、`ADR-0377` / `ADR-0378`（单机 WAL 归档与 `ArchiveStore` 抽象）

## 背景

`ADR-0386`（Wave 7A）解决了分布式集群在全局单调 `safeTs` 上生成一致基线快照（`TKVS v2` + `cluster-manifest.json`）的问题，但若要在任意历史时间点 $T$ 执行 Point-in-Time Recovery（PITR），仅靠周期性基线快照还不够，仍需补齐以下 3 块闭环：

1. **Per-Region 增量提交日志**：`ParticipantRuntime` 此前未持久化已提交事务流，既无法支持快照后的增量 PITR 重放，也无法在本地快照后追加崩溃恢复。
2. **跨 Region 2PC 边界裁决权威源**：若目标恢复时刻 $T$ 恰好切在跨 Region 2PC 提交的临界窗口（`r1` 已落盘且归档、`r2` 尚未归档），没有 Metadata 权威决策就无法区分“应前滚补全”还是“应 Fail-Closed 排除”。
3. **离线洁净恢复执行器与网关控制面**：缺少从 `ArchiveStore`（本地 / S3）读取基线快照 + 增量日志 + Metadata 决策并生成洁净可启动 `TKVS v2` 快照的离线工具，以及向运维/E2E 暴露的 `CLUSTER.TSO`、`CLUSTER.PITR.FLUSH` 与 `INFO pitr`。

## 决策

### 1. Per-Region 不可变提交日志（`RegionCommitLog` + `RegionCommitLogArchiver`）

- 每个 Participant 在 `<dataDir>/commitlog/` 下维护追加式、CRC32 帧校验、落盘即 `fsync` 的段文件 `seg-<20d>.clog`（格式 `TKCL v1`）：
  - 文件头：`magic="TKCL"(4B) | version=1(4B) | segmentSeq(8B) | regionId(UTF)`
  - 记录帧：`payloadLen(4B) | crc32(4B) | payload(seq, txnId, startTS, commitTS, wallMillis, involvedRegions[], mutations[])`
- `TransactionParticipant` 在 `commitLocked` 真实提交路径通过 `CommitLogListener` 严格一次性写入（重试幂等短路路径绝不重复记账）。
- `ParticipantRuntime` 启动恢复顺序：先加载 `TKVS v2` 本地快照（取得 `snapshotSafeTs`），再重放本地 `commitlog` 中所有 `commitTS > snapshotSafeTs` 的已提交事务，消除两次快照间的本地崩溃丢数。
- 启用 `ClusterArchiveConfig` 时，`RegionCommitLogArchiver` 后台定期（默认 1000ms）及收到 `TXN_PITR_FLUSH` / `TXN_CHECKPOINT` 时滚动封口段文件，严格遵循 **先上传 `seg-<20d>.clog`（流式 `putFile` + SHA-256）、后 Put-Once 写入 `seg-<20d>.clog.meta.json`** 的原子提交协议，彻底防脏读。

### 2. Metadata 决策归档（`MetadataDecisionArchiver`）

- `MetadataRuntime` 在 `ClusterArchiveConfig` 启用时，同步记录所有进入 `PREPARED` / `COMMITTED` 态的全局事务决策（含 `txnId`、`state`、`startTS`、`commitTS`、`primary` 与全量 `regionMutations`），定期及响应 `TXN_PITR_FLUSH` 时封口为 CRC32 校验段 `decisions-<20d>.mlog`（格式 `TKMD v1`），按“先 `.mlog`、后 `.meta.json`”顺序归档至 `clusters/<clusterId>/metadata/`。

### 3. 阻塞型 `TXN_PITR_FLUSH` RPC 与 Gateway `@admin` 观测/控制命令

- 新增 `RpcMessageType.TXN_PITR_FLUSH(42)` / `TXN_PITR_FLUSH_RESPONSE(43)`；与 `TXN_CHECKPOINT` 一致，在 `MultiRaftEndpoint.handleAsync` 中卸载到守护线程池 `blockingRpcExecutor` 执行（30s 超时、0 重试），严禁阻塞 Netty `EventLoop`。
- 在 Gateway 注册两个 `@admin` 无键命令（纳入 `AclPolicy.ADMIN_COMMANDS` 与 `KEYLESS_COMMANDS`）：
  - `CLUSTER.TSO`：向权威 Metadata TSO 按需申请 1 个全局单调 HLC 时间戳并返回，供备份/PITR 锚定精确时间点。
  - `CLUSTER.PITR.FLUSH`：并行触发 Metadata 与全部 Region 执行同步封口与归档上传，消除时间窗口尾部的异步延迟。
- `INFO pitr` 暴露 `cluster_pitr_enabled`、`cluster_pitr_backend`、`cluster_pitr_cluster_id`、`cluster_tso_last`。

### 4. 两阶段离线洁净集群 PITR 恢复器（`ClusterPitrRestorer` + `ClusterPitrRestoreCli`）

- **仅支持离线洁净目录恢复**：绝不原地热覆盖在线存储节点数据目录；目标目录若包含用户数据文件（自动忽略 ext4 PVC 的 `lost+found`）且未显式传入 `--force-clean`，直接 Fail-Closed 拒绝。
- **全链路完整性校验**：
  1. 从 `ArchiveStore` 筛选 `safeTs <= targetTs` 的最新已提交 `cluster-manifest.json`（校验 `manifestSha256`）；
  2. 流式拉取并校验每个 Region `checkpoint.snap` 的 `sizeBytes`、`sha256` 与 `TKVS v2` 尾部 32B SHA-256；
  3. 仅读取带合法 `.meta.json` 的 `.clog` 与 `.mlog` 段，严格校验 SHA-256 与逐帧 CRC32，任意单字节损坏立即 Fail-Closed 报错。
- **Pass 1 跨 Region 2PC 原子裁决**：
  - 单 Region 提交或全量参与 Region 均归档的多 Region 提交 → 直接准入；
  - 跨 Region 临界部分提交（部分 Region 缺失归档）：查归档 `decisions-*.mlog` 中该 `txnId` 是否已有 `PREPARED`/`COMMITTED` 决策且 `commitTS <= targetTs` 且包含全部 `involvedRegions` 变更；若有则确定性前滚补全缺失 Region（`reconstructedTxns++`），否则 Fail-Closed 从所有 Region 整笔排除（`rejectedPartialTxns++`），绝不泄露半边脏写。
- **Pass 2 确定性重放与比特级幂等输出**：
  - 按 `(commitTS ASC, txnId ASC)` 全序重放准入事务，基于有序 `TreeMap<byte[], byte[]>` 为各 Region 原子落盘 `TKVS v2`（`safeTs = targetTs`），相同输入重复执行产出 100% 比特级一致的快照 SHA-256。
- **凭据安全红线**：`ClusterPitrRestoreCli` 严禁命令行传 `--s3-access-key` / `--s3-secret-key`，强制仅从 `TIERING_CLUSTER_PITR_S3_ACCESS_KEY` / `TIERING_CLUSTER_PITR_S3_SECRET_KEY` 环境变量读取。
