# ADR-0394: Wave 10A — 集群有界内存治理、Gateway 有界高并发、并行 2PC 与 `FileChannel.force(false)`

- **状态**：Accepted（`v7.1.0` · Wave 10A）
- **前置**：[ADR-0350](ADR-0350-container-level-disk-fault-injection.md)（容器级磁盘故障 Fail-Closed）、[ADR-0386](ADR-0386-cluster-safe-ts-snapshot-and-s3-manifest.md)（Safe-TS 一致快照）、[ADR-0387](ADR-0387-region-commit-log-and-cluster-pitr-restore.md)（Per-Region Commit Log 与 PITR）、[v7.0.1 JFR 报告](../benchmark/v7.0.1-jfr-optimization-report.md)

---

## 1. 背景与实勘诊断

对 `v7.0.2`（`e93fcd5`）的分布式事务运行时栈（`GatewayRuntime → CoordinatorRuntime → MetadataRuntime + ParticipantRuntime`）逐行实勘，定位到阻碍高并发稳定性与吞吐的 5 项结构性缺陷：

1. **生产级无界堆内存泄漏与 MVCC 读锁瓶颈**：
   - `TransactionParticipant.states` / `txnLocks`、`TransactionLifecycleManager.txns`（含 `TxnTimeoutScheduler` 每秒 O(total_ever) 全表扫描）以及 `TransactionMetadataState.entries` / `lifecycle` 永不淘汰终态记录；
   - `ParticipantRuntime` 未启用 `BatchGcExecutor` 周期回收历史 MVCC 版本，且 `MvccStorageEngine` 在写路径持有全局 `synchronized(index)`、在读路径 `latestValue`/`read` 每次执行 `List.copyOf`。
2. **Gateway 8 线程阻塞饥饿与编解码枚举克隆**：
   - `GatewayRuntime` 使用固定 `Math.min(8, cores)` 线程的 `KeyShardExecutor` 执行阻塞 `.join()` 网络 RPC，限制全局在途并发度 `<= 8`，严重饿死下游 Group Commit；
   - `TxnRpcCodec.decodeResponse()` 每次响应两次调用 `TxnMessages.Status.values()`，`TxnMetaCodec.decode()` 每次调用 `TxnMetaCommand.Type.values()`。
3. **2PC 冗余生命周期落盘与跨 Region 串行循环**：
   - `CoordinatorRuntime` 将 `TransactionLifecycleManager(metadata)` 绑定到远端元数据日志，导致每笔事务在 `REGISTER`/`PREPARE`/`COMMIT` 之外额外触发 2 次同步 `TXN_METADATA` `fsync` RPC（`LIFECYCLE ACTIVE` + `LIFECYCLE COMMITTED`）；
   - `DistributedTxnRouter.commit()` 对跨 Region `prewrite`、`commit`、`rollback` 逐 Region 串行 `.join()`。
4. **日志层 `FileOutputStream.getFD().sync()` 元数据刷盘与流拷贝开销**：
   - `RegionCommitLog`（`TKCL v1`）与 `TransactionMetadataService`（`txn-meta.log`）通过 `BufferedOutputStream` + `DataOutputStream` + `getFD().sync()`（全量 `fsync`）落盘，存在多余元数据刷盘与每条 `ByteArrayOutputStream` 分配。
   - 由于 `ParticipantRuntime` 每进程仅 1 个活跃 `.clog` 文件（`1 SQE/enter`），按 [ADR-0393](ADR-0393-centralized-iouring-direct-wal.md) 实证结论不强接 `io_uring_direct`，改为纯 Java `FileChannel` 批量写入 + `force(false)`（`fdatasync`），100% 保持 `TKCL v1` 与 S3 PITR 字节级兼容。
5. **`FileRaftLog.forceAll()` 吞掉 `IOException`**：
   - `FileRaftLog.forceAll()` 在 `catch (IOException ignored)` 中静默吞掉 `force()` 异常，且每次 `append()` 对所有已封口旧段重复 `force()`，违背 `ADR-0350` Fail-Closed 语义。

---

## 2. 核心决策

### 2.1 有界内存治理与安全 MVCC 并发/GC
- **`TransactionParticipant`**：`txnLocks` 替换为固定 1,024 槽分段锁数组（零对象分配）；`states` 仅保留全部活跃状态（`LOCKED`）与有界 FIFO 终态窗口（默认 `65,536` 条，支持测试配置）；追踪 `activeCheckpointCount` 与 `maxCommittedTs` 供安全 GC 决策。
- **`TransactionLifecycleManager`**：拆分 `activeTxns`（仅活跃事务，`expiredCandidates`/`activeCount`/`preparedCount` 降至 O(active)）与有界 `terminalTxns`（默认 `4,096` 条，保留近期终态查询兼容 `TransactionLifecycleTest`）。
- **`TransactionMetadataState`**：对终态 `entries`（`COMMITTED`/`ROLLED_BACK`）与终态 `lifecycle`（`COMMITTED`/`ROLLED_BACK`/`EXPIRED`）施加 FIFO 有界窗口（默认 `16,384` 条，活跃非终态永不淘汰）。
- **`MvccStorageEngine` & `BatchGcExecutor` & `ParticipantRuntime`**：
  - 所有写方法已发布不可变快照列表至 `ConcurrentHashMap`，因此 `latestValue`/`read` 零拷贝直读（去 `List.copyOf`），`putVersion`/`deleteVersion`/`deleteVersionGroups` 改用 `ConcurrentHashMap` 按键桶锁 + 单调尾追加免排序；
  - 修正 `BatchGcExecutor` 规划边界（按最高非 `LOCK` 可见版本索引 `lastVisibleIdx` 截断，防止并发 `LOCK` 下误收最新已提交版本）；
  - `ParticipantRuntime` 启动周期性安全 `BatchGcExecutor`（仅在无活跃 `checkpoint` 时执行，且 `safePoint` 严格不高于所有活跃锁 `startTS` 与保守回退窗口）。

### 2.2 Gateway 有界虚拟线程分键执行器与 Codec 零克隆
- 在 `tiering-server` 抽象轻量化 `CommandExecutor` 接口（`KeyShardExecutor` 实现之并保持 `supportsWriteBatching() = true`，单机热路径零变化）。
- 新增 `BoundedVirtualKeyExecutor`（256 键哈希条带 + JDK 25 Virtual Threads 按条带串行排空保证**同键严格 FIFO、异键高并发**），并通过以下双重防线防止突发连接压爆下游 Participant：
  1. **有界并发许可 `Semaphore(maxInFlight)`**（默认 `256`，可通过 `--gateway-max-inflight` / `TIERING_GATEWAY_MAX_INFLIGHT` 配置，范围 `[16, 4096]`）；
  2. **有界排队上限 `maxQueued`**（默认 `maxInFlight * 16`），超限立即返回 `ERR server busy or shutting down` 实施背压。
  - 条带队列使用 `ReentrantLock` 保护，彻底避免虚拟线程 carrier pinning。
- `TxnRpcCodec` 与 `TxnMetaCodec` 静态缓存 `STATUS_VALUES` / `TYPE_VALUES` 数组，清零每次编解码的 `values()` 数组克隆。

### 2.3 消除冗余 `LIFECYCLE` 落盘与并行化跨 Region 2PC
- `CoordinatorRuntime` 改用纯内存 `new TransactionLifecycleManager()`（`REGISTER`/`PREPARE`/`COMMIT`/`ROLLBACK` 已完整持久化至 `TransactionMetadataService`），每笔事务直接减少 **2 次网络 RTT + 2 次 `txn-meta.log` `fsync`**；保留 `new TransactionLifecycleManager(metadata)` 构造兼容既有生命周期持久化单测。
- `DistributedTxnRouter.commit()` / `rollback()` 在涉及多 Region（`regions.size() > 1`）时使用 `CompletableFuture` 并行扇出 `prewrite`、`commit` 与 `rollback`，单 Region 走零额外分配直连路径；任一 Region `prewrite` 失败仍精确收集所有成功 Region 并行回滚。

### 2.4 `FileChannel + force(false)` 持久化升级（100% 兼容 `TKCL v1` 与 `ADR-0350`）
- `RegionCommitLog` 与 `TransactionMetadataService` 在既有 Leader-Follower Group Commit 框架内，将 `FileOutputStream + BufferedOutputStream + getFD().sync()` 升级为 `FileChannel` + 可复用 `ByteBuffer` 单次批量 `write` + `channel.force(false)`（`fdatasync`）；写入失败时 `channel.truncate(prevPos)` 回滚半帧字节，确保崩溃恢复与 `ENOSPC`/`EROFS` 严守 Fail-Closed。
- `RegionCommitLog` 建段头与 `rotateAndSeal()`/`close()` 保留 `force(true)` 确保目录与元数据落盘，线格式 100% 维持 `TKCL v1`，与 `RegionCommitLogArchiver` / `ClusterPitrRestorer` 零改动兼容。

### 2.5 `FileRaftLog` Fail-Closed `IOException` 传播修复
- `FileRaftLog.append()`（`Durability.SYNC`）改为仅刷活跃尾段且真实传播 `IOException`（转换为 `IllegalStateException`）；`sync()` 真实传播 `IOException`；`Durability.ASYNC` 后台定时刷盘记录 `WARN` 日志不静默吞错。

---

## 3. 验证与 Go/No-Go 门禁

- **先行证伪测试**：10 万笔连续事务有界堆增长断言、Gateway 并发 Semaphore 上限与超限背压断言、跨 Region 并行 2PC 冲突与回滚恢复、并发 `LOCK` 下 MVCC GC 保留最新提交值、`FileRaftLog` 同步落盘异常传播。
- **质量与性能门禁（真机 WSL2 `ext4` 3 轮交替 A/B + JFR）**：
  - 跨 Region 2PC 并发写（`c=16`）吞吐 **`>= 1.8×`**（vs `v7.0.2`）；
  - 单 Region 基线 `SET`（`c=16`）吞吐 **`>= 1.5×`**、`errors = 0`；
  - JFR `TxnRpcCodec.values()` 分配 **`0.0%`**、`jdk.VirtualThreadPinned` 无异常抖动；
  - `spotbugs:check` 0 bugs，全量单元测试与容器/磁盘故障测试全绿。
