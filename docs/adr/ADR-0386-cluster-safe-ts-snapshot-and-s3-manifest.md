# ADR-0386: 分布式集群全局 Safe-TS 一致快照与 S3 原子清单提交协议

- **状态**：已实施（Wave 7A / `v6.8.0`）
- **日期**：2026-12-07
- **关联 ADR**：[ADR-0083](ADR-0083-distributed-transaction-rpc.md)、[ADR-0093](ADR-0093-distributed-runtime.md)、[ADR-0376](ADR-0376-consistent-physical-snapshot.md)、[ADR-0378](ADR-0378-s3-archive-and-pitr-restore.md)

## 背景与问题

1. **Gateway 局部 TSO 无法支撑跨节点全局一致切面**：`CoordinatorRuntime` 此前在进程内各自实例化 `new TimestampOracle()`，多 Gateway 实例间不存在单调全局时间戳权威。
2. **Region 快照缺少 Safe-TS 锁排空屏障**：`TransactionParticipant.checkpoint()` 此前直接以 `Long.MAX_VALUE` 扫描 MVCC，不等在途 `LockTable` 锁排空，跨 Region 并发 2PC 期间可能产出撕裂快照（`r1` 包含新事务而 `r2` 缺失）。
3. **S3 分布式快照缺少原子提交哨兵**：多 Region 并发上传对象时，若中途某 Storage 节点失败或网络中断，需要严格防止对象存储上残留的半成品目录被恢复器误读。

## 决策

### 1. Metadata 持久化单调 TSO（`TXN_TSO`，严格 `batch=1` 零客户端预取）

- 新增 RPC 类型 `TXN_TSO (40)` / `TXN_TSO_RESPONSE (41)`，由 `MetadataRuntime` 托管全局单调 HLC（`HybridLogicalClock`）。
- **持久化安全窗口（PD TSO 语义）**：`MetadataRuntime` 在 `data-dir/tso.state` 持久化 `persistedCeiling`（每次超前落盘 3s 逻辑窗口并 `fsync`）；重启时先推进 HLC 越过 `persistedCeiling` 再对外服务，保证跨重启严格单调不回退。
- **严禁 Gateway 本地批量预取（强制 `batch=1`）**：`TimestampOracle.remote(...)` 每次按需向 Metadata 申请单个时间戳。
  - **数学不变量证明**：由于 `DistributedTxnRouter.commit()` 严格先完成全部 Region `prewrite`（在所有参与 Region 的 `LockTable` 落锁）后再申请 `commitTS`，且 Gateway 无本地预取缓存：
    `prewrite_all(T) < allocate_commitTS(T) < allocate_safeTs(S) < drain_locks_all(S)`
  - 任意 `commitTS <= safeTs` 的事务必然已在 `safeTs` 分配前完成所有参与 Region 的 `LockTable` 落锁；而 `safeTs` 之后新申请的 `commitTS` 严格 `> safeTs`（对 `scan(..., safeTs)` 不可见）。因此，只需等待各 Region `LockTable` 中 `startTS <= safeTs` 的锁排空，即可零全局停写地获得严格的跨 Region 外部一致性快照。
- **多副本 Metadata 边界诚实声明**：当前 `MetadataRuntime` 尚未将 TSO 窗口状态做跨副本 Raft 复制（`TD-047`）；集群模式下可通过 `tso-node` / `tso-port`（Helm 默认指向 `meta-0` 单一权威端点）避免多副本 TSO 脑裂。

### 2. Safe-TS 锁排空屏障与 `TKVS v2` 校验和快照

- `TxnMessages.Commit` 扩展向后兼容字段 `involvedRegions`（为 Wave 7B 跨 Region 边界事务裁决打底）。
- `TXN_CHECKPOINT` 支持 `CheckpointRequest(snapshotId, safeTs, lockWaitTimeoutMillis, archiveToS3)`（空 payload 保持兼容旧调用）。
- `TransactionParticipant.checkpoint(request)`：
  1. 在 `safeTs < Long.MAX_VALUE` 时循环检测 `LockTable` 是否存在 `lock.startTS() <= safeTs` 的阻塞锁；`startTS > safeTs` 的新热写全程不阻塞；
  2. 超时仍有阻塞锁时 **Fail-Closed 返回 `LOCK_WAIT_TIMEOUT` 错误**，绝不产出撕裂快照；
  3. 排空后调用 `engine.scan(null, null, safeTs)`，原子写入 **`TKVS v2`**（`magic="TKVS"`, `version=2`, `safeTs`, `regionId`, `entryCount`, 键值条目, 尾部 32 字节 `SHA-256`）；`loadSnapshotIfPresent` 同时兼容 `v1` 与 `v2`，并对 `v2` 强制校验尾部 `SHA-256`（单字节篡改即 Fail-Closed 拒绝加载）。

### 3. S3 两阶段提交与 `cluster-manifest.json` 原子哨兵

直接复用 `tiering-storage` 零依赖 `S3ArchiveStore` / `LocalFilesystemArchiveStore`：

```text
<prefix>/clusters/<clusterId>/snapshots/<snapshotId>/
  regions/<regionId>/checkpoint.snap      # Phase 1：各 Participant 流式 Put-Once 上传（带 x-amz-content-sha256）
  regions/<regionId>/region-meta.json     # Phase 1：单 Region 摘要与 commitLogWatermarkSeq
  cluster-manifest.json                   # Phase 2：全部 Region 成功且 Coordinator 核验后最后写入的原子哨兵
```

- **防半成品与防脏读**：任一 Region 失败或摘要核验不通过，Coordinator 立即中止且**绝不写入 `cluster-manifest.json`**；`ClusterSnapshotCoordinator.listValidManifests()` 严格只认存在且 `manifestSha256` 校验通过的清单，缺失清单的残余目录对读取与恢复路径完全不可见。

## 验证

- `ClusterSafeTsSnapshotFalsificationTest`：
  1. 持久化 TSO 跨重启严格单调 + 禁止 `nextBatch(n > 1)` 预取；
  2. 200ms 慢提交跨 Region 2PC 并发写入期间发起 `executeConsistentSnapshot()`，断言 Safe-TS 屏障等待在途锁排空、新写 `startTS > safeTs` 不受阻塞，且恢复后跨 Region 事务 100% 全有或全无（零撕裂）；
  3. 注入僵死阻塞锁超时触发 `LOCK_WAIT_TIMEOUT` Fail-Closed；
  4. 注入单 Region 故障/不可达，断言归档中不生成 `cluster-manifest.json`，`listValidManifests()` 返回空（零脏读）；
  5. `TKVS v2` 单字节篡改触发 `IOException` 拒绝加载。
