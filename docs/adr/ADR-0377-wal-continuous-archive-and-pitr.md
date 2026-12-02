# ADR-0377: WAL 连续归档与内核 PITR 回放引擎（Wave 4 K3-2）

- **状态**：Accepted
- **日期**：2026-12-01
- **关联**：Wave 4 K3-1（ADR-0376 真一致物理快照）、Wave 3C K1（`CLEAR_ALL` 屏障与 `Manifest` v2 `clearEpoch`）、后续 K3-3（S3 归档后端、PITR 离线 CLI 与控制台向导）

---

## 1. 背景与目标

K3-1 已解决单点真一致物理快照（`snapshots/snap-*` 含 `snapshot-manifest.json`、分片 WAL 位点向量 `walPositions[]` 与全文件 SHA-256）。要达成生产级按时间点恢复（Point-in-Time Recovery, PITR），内核需补齐两部分核心能力：

1. **不可变封闭 WAL 段连续归档**：以兼容对象存储（S3/RustFS/MinIO）的不可变 `Put-Once` 语义持续归档各分片已封口 WAL 段，避免因 `FLUSHALL` 裁剪或磁盘滚动丢失历史恢复链，并消除 `preallocate=true` 下的全零尾区放大。
2. **Fail-Closed 隔离目录 PITR 回放引擎**：给定基线一致快照与目标恢复时间点 `T`（或 `LATEST`），在独立隔离目标目录内严格执行「基线验证 -> 多分片归档链连续性与 SHA-256 强检 -> 跨分片 `CLEAR_ALL` 屏障两阶段回放 -> 审计摘要输出」。

---

## 2. 决策

### 2.1 按 S3 不可变对象语义抽象 `ArchiveStore`
- 定义 `io.tieringkv.storage.archive.ArchiveStore` 最小公共接口：`putObject(key, content, contentLength, expectedSha256)`（幂等去重，同 key 内容冲突抛 `ArchiveConflictException`）、`openObject(key)`、`exists(key)`、`listKeys(prefix)`、`deleteObject(key)`。
- **严禁原地追加、随机写与目录重命名 API**：K3-2 落地 `LocalFilesystemArchiveStore`（单对象写 `.tmp -> force(true) -> ATOMIC_MOVE` 模拟 S3 原子可见性），K3-3 接入 `S3ArchiveStore` 零接口返工。
- 对象键布局：`wal/shard-XX/%06d.log` + `wal/shard-XX/%06d.meta.json`；**严格先写 `.log` 后写 `.meta.json`**，以 `.meta.json` 作为该段归档提交哨兵，彻底避免半上传段可见。
- 独立元数据 `WalArchiveSegmentMeta`（纯 JDK 零依赖 JSON）：记录 `formatVersion=1`、`shardCount`、`shardId`、`sequence`、`logicalBytes`、`recordCount`、`minTimestampMillis`、`maxTimestampMillis`、`minClearEpoch`、`maxClearEpoch`、`clearEpochs[]`、`sha256`、`archivedAtEpochMillis`。

### 2.2 封闭段归档、预分配零尾剥离与归档水位裁剪守卫
- **只归档已封口不可变段**：`WalArchiver` 仅扫描 `seq < currentActiveSequence` 的历史封闭段；同时支持可配置的 RPO 滚动周期（`wal.archive.timeout-seconds`，默认 `60`，`<=0` 禁用）与显式 `archiveNow(boolean forceRotate)`，对有新写的活跃段先封口再归档。
- **预分配零尾剥离**：归档前经 `WALReader` 校验整段记录 CRC32C 至干净逻辑 EOF（遇预分配全零尾区即止，若遇损坏立即拒绝归档），仅流式上传精确 `[0, logicalBytes)` 区间，避免 4 MB–64 MB 零填充放大，同时保持与 `snapshot-manifest.json` 逻辑偏移完全字节对齐。
- **归档安全水位守卫（防 `FLUSHALL` 抢删未归档段）**：`WALShard` 维护 `archivedSequence` 原子水位；启用归档时，`pruneSegmentsBefore(keepFromSequence)` 强制钳制 `effectiveKeep = min(keepFromSequence, archivedSequence + 1)`，绝不删除任何尚未落入 `ArchiveStore` 的封闭 WAL 段。
- **默认开关**：`wal.archive.enabled` 默认 `false`（显式配置 `local-dir` 开启），避免未规划归档盘的单机双倍占盘。

### 2.3 多分片断链强检、两阶段 `CLEAR_ALL` 回放与 `VECTOR.ADD` 边界
- **严格连续性校验（`WalArchiveChainValidator`）**：
  - 校验全部分片 `i ∈ [0, S)` 拓扑 `shardCount == S`；
  - 若需回放（`targetTimestampMillis > baseSnapshot.createdAt` 或 `LATEST`），校验 `baseSeq[i]` 存在且 `logicalBytes >= baseOffset[i]`；
  - 对覆盖目标时间窗口的段序列逐一断言严格连续 `seq == prev + 1`（含空段元对象占位），**任意分片缺任意一段即抛 `WalArchiveGapException` 列出精确缺口 `(shardId, missingSeqs)`，绝不静默跳过**；
  - 回放前验证每一目标 `.log` 的实际字节数、SHA-256 与 CRC32C。
- **两阶段跨分片 `CLEAR_ALL` 回放与冷层防复活**：
  - Phase A 扫描各分片自 `(baseSeq[i], baseOffset[i])` 至 `entry.timestamp() <= targetTs` 的全部合法 `CLEAR_ALL(epoch)`，取跨全部分片均已提交的最大 `effectiveClearEpoch`；
  - Phase B 若 `effectiveClearEpoch > baseClearEpoch` 则清空目标热/冷层与默认 KV 向量并推进 `clearEpoch` 后自屏障偏移重放；否则载入基线快照自基线偏移重放；
  - 过期判定以 `targetTimestampMillis` 为参考时钟（`LATEST` 模式以最大重放时间戳与当前时钟较大值为准）；`DELETE` 与覆盖 `PUT` 同步向隔离冷层写墓碑，杜绝冷层旧值复活。
- **路径 B 多集合向量（`VECTOR.ADD`）边界（方案 V1）**：
  - PITR 精确时间点回放覆盖 **全量 KV（热+冷+TTL+FLUSHALL）与路径 A Typed KV 向量（`VSET`）**；
  - 路径 B 多集合向量（`VECTOR.ADD / DEL / DROP`，不经过 WAL）恢复至基线快照精确切面，并在 `PitrRecoveryReport` 中以 `vectorScope = "PITR_TYPED_KV_AND_BASE_SNAPSHOT_COLLECTIONS"` 及完整集合清单显式审计。

### 2.4 恢复输出强隔离与 4 步 Fail-Closed 流程
- `PitrRecoveryCoordinator` 拒绝非空目标目录或与基线快照/源目录重叠的路径；
- 严格按「`SnapshotVerifier.verify` -> `WalArchiveChainValidator.validate` -> 独立临时目录重建并回放 -> 原子发布 `wal/`、`cold/`、`vector/` 与 `pitr-recovery-report.json`」执行，任一阶段失败自动清扫临时目录且 0 污染活跃数据与基线快照。

---

## 3. 后果与后续衔接

- K3-2 在本地盘 `LocalFilesystemArchiveStore` 上完整闭环归档、断链校验与 PITR 恢复内核；
- K3-3 只需新增 `S3ArchiveStore`（实现 `ArchiveStore` 5 个方法）、快照包对象同步及离线 CLI / 控制台 PITR 向导，内核逻辑零返工。
