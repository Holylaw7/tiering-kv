# ADR-0398: Wave 10E — 跨 Region 2PC Presumed Abort（预设中止）与有界批量异步 Finalize

- **状态**：Accepted（`v7.1.0` · Wave 10E · 收官波，Tech Lead 拍板选型 `1 / 1 / 1`）
- **前置**：[ADR-0083](ADR-0083-distributed-transaction-protocol.md)（分布式 2PC 协议）、[ADR-0084](ADR-0084-transaction-metadata-raft.md)（事务元数据日志）、[ADR-0087](ADR-0087-transaction-decision-ordering.md)（决策排序与恢复）、[ADR-0089](ADR-0089-distributed-lock-resolver.md) / [ADR-0092](ADR-0092-distributed-lock-resolver.md)（分布式锁解析）、[ADR-0350](ADR-0350-container-level-disk-fault-injection.md)（容器级磁盘故障 Fail-Closed）、[ADR-0386](ADR-0386-cluster-safe-ts-snapshot-and-s3-manifest.md)（Safe-TS 一致快照）、[ADR-0387](ADR-0387-region-commit-log-and-cluster-pitr-restore.md)（`TKCL v1` & `TKMD v1` S3 PITR）、[ADR-0394](ADR-0394-cluster-hardening-2pc-parallel-and-fdatasync.md)（Wave 10A 并行 2PC 与 `fdatasync`）、[ADR-0395](ADR-0395-single-region-1pc-dekker-fence-and-tso-batching.md)（Wave 10B 单 Region 1PC、Dekker 栅栏与 WAL-before-Apply）

---

## 1. 背景与实勘基线（Context & Verified Baseline）

Wave 10A（`ADR-0394`）与 Wave 10B（`ADR-0395`）落地后，单 Region 写入（`SET_1R c=16`）已跃升至 **`5,879.8 ops/s`**（P50 `2.55 ms`），但跨 Region 分布式事务（`MSET_2PC c=16`）仍停留在 **`1,318.6 ops/s`**、**P50 `11.82 ms`**、**P99 `21.75 ms`**（数据来源：[v7.1.0-wave10b-report.md](../benchmark/v7.1.0-wave10b-report.md)，4 节点独立 JVM 真实环回 TCP + WSL2 原生 `ext4`）。

基于 `develop @ 2239cc9a` 对 `tiering-cluster` 完整事务运行时栈的只读实勘，定位出跨 Region 2PC 关键路径上的结构性瓶颈：

### 1.1 现状关键路径剖析（`6` 阶段串行网络 RTT + `4×` 串行 `fdatasync`）

[DistributedTxnRouter.commit()](../../tiering-cluster/src/main/java/io/tieringkv/transaction/router/DistributedTxnRouter.java) 当前每笔跨 Region 事务严格串行执行以下 6 步：

| 步骤 | 执行动作 | 目标节点 | 持久化开销 | 本质作用 |
| :---: | :--- | :--- | :---: | :--- |
| 1 | `begin()` → `TXN_TSO_BATCH` | `MetadataRuntime` | `0`（在途合批） | 分配 `startTS` |
| **2** | **`metadata.register(txnId, primary, startTS, byRegion).join()`** | `MetadataRuntime` | **`fdatasync #1`**（`txn-meta.log`） | 仅提前登记 `REGISTERED` 与 `byRegion`，**尚无提交决策** |
| 3 | 并行 `region.prewrite(txn, mutations).join()` | 全部参与 `Participant` | `0`（纯内存 `LockTable` + MVCC `LOCK`） | 冲突检查与加排他锁 |
| 4 | `commitTS = oracle.nextTimestamp()` | `MetadataRuntime` | `0`（在途合批） | 分配 `commitTS` |
| **5** | **`metadata.prepare(txnId, commitTS).join()`** | `MetadataRuntime` | **`fdatasync #2`**（`txn-meta.log`） | **真正的全局原子提交决策点**（含 `MetadataDecisionArchiver` 归档） |
| **6** | **并行 `region.commit(txn, commitTS, mutations, involved).join()`** | 全部参与 `Participant` | **`fdatasync #3`**（各 Region `RegionCommitLog` 并行 GroupCommit） | **WAL-before-Apply 落盘 + 发布 MVCC 可见版本 + 释放锁** |
| **7** | **`metadata.commit(txnId, commitTS).join()`** | `MetadataRuntime` | **`fdatasync #4`**（`txn-meta.log`） | **纯状态清理（`PREPARED → COMMITTED`）**，事务在步骤 6 结束时已 100% 持久且全局可见 |

**核心洞察**：
- 步骤 2（`REGISTER`）在标准 **Presumed Abort 2PC（Mohan & Lindsay, 1986）** 下完全冗余：提交决策落盘前任何崩溃默认视为 **ABORT**，无需为未决策事务写盘，且回滚路径（`prewrite` 冲突）同时省去 `metadata.rollback()` 落盘；
- 步骤 7（`metadata.commit()`）阻塞在客户端 ACK 之前，但步骤 5（`txn-meta.log` `PREPARED` 全量决策）与步骤 6（全参与 Region `RegionCommitLog` `TKCL v1` + MVCC 发布）均已 100% 落盘完成，完全可以解耦为**有界、合批、可重试的异步 Finalize**；
- 压缩后关键路径从 **`4×` → `2×` 串行 `fdatasync`**（仅保留 `#1` Metadata 原子 `DECIDE_COMMIT` 与 `#2` 并行 Participant `RegionCommitLog`），RTT 由 `6 → 4`，预计将 `MSET_2PC (c=16)` 推升至 **`>= 2,400 ops/s`**、P50 压降至 **`<= 6.5 ms`**。

### 1.2 只读实勘识别的 6 条隐性约束与潜在缺陷（Hidden Constraints）

1. **`TransactionMetadataService.applyLocal()` 存在潜在 WAL-before-Apply 顺序缺口（`ADR-0350`）**：
   - [TransactionMetadataService.java:144-148](../../tiering-cluster/src/main/java/io/tieringkv/transaction/metadata/TransactionMetadataService.java) 现状先执行 `state.apply(...)` 再调用 `appendLog(...)`（`fdatasync`）。在 `ENOSPC`/`EROFS` 磁盘故障下，即使 `appendLog` 抛异常令 RPC 返回 `ERROR`，`MetadataRuntime` 内存中仍已残留下幽灵 `PREPARED` 记录！Wave 10E 必须一并反转为严格 **WAL-before-Apply**（先 `appendLog` 落盘，成功后再 `state.apply`）。
2. **`CoordinatorCrashRecoveryTest.crashAfterCommitNoPending()` 存量单测契约**：
   - [CoordinatorCrashRecoveryTest.java:149-161](../../tiering-cluster/src/test/java/io/tieringkv/transaction/CoordinatorCrashRecoveryTest.java) 使用 5 参 `new DistributedTxnRouter(oracle, regionOf, clients, metadata, metrics)`，调用 `router.commit(txn)` 后**立即**调用 `metadata.close()`（未等待任何异步队列）并硬断言 `recovered.state().pending().isEmpty()`。因此既有 5 参 / 8 参单测构造必须维持同步 Finalize（`asyncFinalizeEnabled = false`），由 `CoordinatorRuntime` 与显式配置构造默认开启异步 Finalize。
3. **`CoordinatorCrashRecoveryTest.metadataStateApplyUnknownTxnNoop()` 存量单测契约**：
   - [CoordinatorCrashRecoveryTest.java:342-346](../../tiering-cluster/src/test/java/io/tieringkv/transaction/CoordinatorCrashRecoveryTest.java) 硬断言 `state.apply(TxnMetaCommand.prepare("ghost", 1))`（空 `regionMutations`）必须保持 **no-op**（`state.get("ghost") == null`）。因此原子 `DECIDE_COMMIT` 复用 `TxnMetaCommand.Type.PREPARE` 时，**仅当 `!command.regionMutations().isEmpty()` 才执行 upsert 新建 `PREPARED`**，空变更集的旧版 `PREPARE` 100% 保持原 no-op 语义。
4. **Presumed Abort 下的孤儿锁（Orphan Lock）恢复闭环与迟到 `DECIDE_COMMIT` 脑裂防护**：
   - 跳过 `REGISTER` 后，若 Coordinator 在全部/部分 Participant 完成 `prewrite` 后、发送 `DECIDE_COMMIT` 前崩溃，`MetadataRuntime` 中不存在该 `txnId` 记录，重启后的 `router.recover()` 无法感知该锁；而实勘 [ConflictDetector.java](../../tiering-cluster/src/main/java/io/tieringkv/mvcc/ConflictDetector.java)、[ParticipantRuntime.java](../../tiering-cluster/src/main/java/io/tieringkv/runtime/ParticipantRuntime.java) 与 [TransactionParticipant.checkpoint()](../../tiering-cluster/src/main/java/io/tieringkv/transaction/participant/TransactionParticipant.java) 发现：虽然 `LockRecord.expired(nowMillis)` 已实现墙上时钟 TTL（默认 60s），但**尚无任何自动过期锁解析链路**。若不补齐，孤儿锁将永久阻塞该键写入与 `Safe-TS BGSAVE`（`LOCK_WAIT_TIMEOUT`）！
   - 严禁 Participant 单方面盲删过期锁，更必须严防**迟到 `DECIDE_COMMIT` 脑裂**（场景：Coordinator 卡顿超时，锁过期后经 `MetadataRuntime` 查得 `UNKNOWN` 回滚，随后卡顿 Coordinator 苏醒再发 `DECIDE_COMMIT(T)`）。
   - **原子墓碑裁决（不依赖时钟同步）**：新增 `TXN_METADATA_QUERY(txnId, abortIfUnknown)` RPC，并在 `MetadataRuntime` 侧以按 `txnId` 哈希分条的 `ReentrantLock` 串行化同一事务的查询裁决与决策提案：当 `abortIfUnknown == true` 且 `txnId` 为 `UNKNOWN` 时，**先持久化写入 `T -> ROLLED_BACK` 墓碑（WAL-before-Apply + 独立有界墓碑表，不受正常 `COMMITTED` 淘汰窗驱逐）再返回 `ROLLED_BACK`**；此后任何迟到的 `DECIDE_COMMIT(T)` 见到 `ROLLED_BACK` 墓碑一律 **Fail-Closed 拒绝**；若 `txnId` 已为 `PREPARED`/`COMMITTED` 则返回决策供幂等前滚。
5. **Async Finalize 崩溃后 `PREPARED` 重放的 MVCC 幂等性红线**：
   - 若 Coordinator 在异步 `TXN_METADATA_COMMIT_BATCH` 发出前崩溃，重启恢复会重放 `PREPARED(T1)`。经实勘 [TransactionParticipant.commitLocked()](../../tiering-cluster/src/main/java/io/tieringkv/transaction/participant/TransactionParticipant.java#L238-L286)：即便 `T1` 已被释放且同键已被更新事务 `T2 (commitTs2 > commitTs1)` 覆写，甚至 `T1` 已从 `states` 终态窗淘汰，`commitLocked(T1)` 按 `locks.check(key)` 匹配 `txnId == T1` 筛选出的 `lockedMutations` 必为空（`any == false`），直接跳过 `RegionCommitLog` 与 `MvccStorageEngine` 写入返回 `ALREADY`，数学保证绝不以旧值覆盖新版本且保持 MVCC 版本严格单调。
6. **`TransactionMetadataState` 非终态内存上界约束与零虚拟线程钉死（Wave 10A 契约）**：
   - [TransactionMetadataState.java](../../tiering-cluster/src/main/java/io/tieringkv/transaction/metadata/TransactionMetadataState.java) 仅对终态（`COMMITTED`/`ROLLED_BACK`）做有界 FIFO 淘汰（`DEFAULT_MAX_TERMINAL_ENTRIES = 16,384`），**永不淘汰 `PREPARED`**。`AsyncTxnFinalizer` 必须采用**有界队列 + 批量合并 RPC（`TXN_METADATA_COMMIT_BATCH`）+ 满队背压退化同步 + 优雅停机排空**；同时 `AsyncTxnFinalizer` 与 `TransactionMetadataService`（含 GroupCommit 队列与 I/O 锁）全部采用 `ReentrantLock` + `Condition`，**严禁在 `synchronized` 内执行 I/O 或阻塞等待**，确保 `jdk.VirtualThreadPinned = 0` 且后台合批不抬高前台 `DECIDE_COMMIT` P99。
7. **S3 PITR（`TKCL v1` / `TKMD v1`）与 `MultiRaftEndpoint` 非阻塞路由红线**：
   - [MetadataRuntime.java:125-129](../../tiering-cluster/src/main/java/io/tieringkv/runtime/MetadataRuntime.java) 已在 `cmd.type() == PREPARE` 时触发 `MetadataDecisionArchiver.recordDecision()`。复用 `Type.PREPARE` 携带全量 `regionMutations` 后，`MetadataDecisionArchiver`（`TKMD v1`）与 `ClusterPitrRestorer`（`TKCL v1`）**零格式修改 100% 兼容**；且批量 `COMMIT_BATCH` 不必重复记录已归档的 `PREPARED` 决策，反而可减少 `50%` 冗余 `.mlog` 归档体积；
   - 新增 RPC（`TXN_METADATA_COMMIT_BATCH`、`TXN_METADATA_QUERY`）必须在 `RpcMessageType.txn()` 中注册，且含磁盘 I/O 的 `TXN_METADATA_COMMIT_BATCH` 必须加入 [MultiRaftEndpoint.handleAsync()](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/MultiRaftEndpoint.java) 的 `blockingRpcExecutor` 卸载清单，严禁阻塞 Netty EventLoop，严禁虚拟线程 carrier pinning（全链路使用 `ReentrantLock` / `CompletableFuture`，0 `synchronized` 包裹 I/O）。

---

## 2. 方案对比与权衡（Design Options & Trade-offs）

### 2.1 Presumed Abort 元数据命令编码方案

| 维度 | Option A（推荐）：**复用 `TxnMetaCommand.Type.PREPARE` 携带完整 `(primary, startTS, commitTS, regionMutations)`** | Option B：新增 `TxnMetaCommand.Type.DECIDE_COMMIT`（ordinal=5） |
| :--- | :--- | :--- |
| **`txn-meta.log` / `TxnMetaCodec` 兼容性** | **100% 字节级前后兼容**（`TxnMetaCodec` 已为所有命令序列化全部字段，枚举序不变） | 需扩充枚举，旧版本二进制读取新日志报 `invalid ordinal: 5` |
| **存量 `metadataStateApplyUnknownTxnNoop` 兼容** | `!regionMutations.isEmpty()` 时 upsert `PREPARED`，空变更集保持原 no-op，**零测试破坏** | 同样兼容，但增加分支与状态机冗余 |
| **`MetadataDecisionArchiver` (`TKMD v1`) 对接** | **天然命中既有 `cmd.type() == PREPARE` 归档钩子**，零改动 | 需同步修改 `MetadataRuntime` 与所有枚举切换点 |

> **决策**：采用 **Option A**。零线格式破坏、零枚举变更，同时 100% 兼容历史 `txn-meta.log` 与 `TKMD v1` S3 决策归档。

### 2.2 Async Finalize 落盘与合批方案

| 维度 | Option A（推荐）：**有界合批 RPC `TXN_METADATA_COMMIT_BATCH` + 单次 GroupCommit `fdatasync`** | Option B：逐笔异步 `TXN_METADATA(COMMIT)` | Option C：Async Finalize 仅改内存不写 `txn-meta.log` |
| :--- | :--- | :--- | :--- |
| **前台 `MSET_2PC` 延迟 / 吞吐** | 前台仅 `2×` 串行 `fdatasync`；后台每 `50 ms` 或 `512` 笔（首轮 `10 ms / 128` 经 JFR 调优收敛）合并为 **1 次 RPC**（~4 次/s），与前台 `DECIDE_COMMIT` 同批 GroupCommit，竞争开销 `< 1%` | 后台每秒 2,500+ 独立 RPC 与前台抢占线程与 `ioLock` | 前台最快，但重启恢复时间无界恶化 |
| **崩溃恢复与内存有界性** | 重启后 `txn-meta.log` 已收敛为 `COMMITTED`，`pending()` 近似为 `0`，**O(1) 快速恢复** | 重启恢复快，但网络/CPU 开销高 | ❌ `MetadataRuntime` 重启后所有历史 `PREPARED` 全量重放 |
| **背压与停机安全** | 有界队列（默认 `16,384`）满载退化同步 + 停机排空（`<= 2 s`）+ 指数退避重试 | 难以统一限流 | 不适用 |

> **决策**：采用 **Option A**。兼顾极致吞吐、`< 1%` 后台磁盘开销、有界内存与 O(1) 崩溃恢复。

### 2.3 Presumed Abort 过期孤儿锁清理方案

| 维度 | Option A（推荐）：**轻量只读 `TXN_METADATA_QUERY` RPC + 过期锁权威裁决（冲突触发 + 周期巡检）** | Option B：Participant 过期自动盲删 | Option C：仅依赖外部手动调用 `LockResolver` |
| :--- | :--- | :--- | :--- |
| **数据一致性（防误杀已提交事务）** | **100% 严格安全**：仅当锁超 `lockTtlMillis` 且权威 `MetadataRuntime` 确认 `UNKNOWN`/`ROLLED_BACK` 才回滚；若为 `PREPARED`/`COMMITTED` 则幂等前滚补交 | **❌ 违背一致性**：慢协调器刚写完 `DECIDE_COMMIT` 时误删锁可致部分提交/脏写 | 一致，但线上不可自愈 |
| **Safe-TS `BGSAVE` 与热键可用性** | 孤儿锁超时后自动解锁，绝不永久阻塞键写入或 `LOCK_WAIT_TIMEOUT` | 不可用 | ❌ 孤儿锁永久阻塞 `checkpoint(safeTs)` 与同键写 |

> **决策**：采用 **Option A**。零误杀、可自愈，彻底闭合 Presumed Abort 崩溃窗口。

---

## 3. 详细设计与线格式（Detailed Design & Wire Protocol）

### 3.1 新增 RPC 消息类型（`RpcMessageType`）

保持已有 `1..47` 线编码 100% 不变，末尾顺序追加（归入 `RpcMessageType.txn()` 范围）：

| 枚举名 | `wireValue` | 方向 | 卸载至 `blockingRpcExecutor` | 载荷格式（大端序） |
| :--- | :---: | :--- | :---: | :--- |
| `TXN_METADATA_COMMIT_BATCH` | `48` | Gateway/Coordinator → Metadata | **是**（含 `txn-meta.log` `fdatasync`） | `[count: int32] + count × ([txnIdLen: uint16][txnId UTF-8][commitTS: int64])` |
| `TXN_METADATA_COMMIT_BATCH_RESPONSE` | `49` | Metadata → Gateway/Coordinator | 否 | 标准 `TxnRpcCodec.encodeResponse(TxnMessages.Response)`（`OK` / `ERROR`） |
| `TXN_METADATA_QUERY` | `50` | Gateway/Coordinator → Metadata | **是**（`abortIfUnknown=true` 时需落盘 `ROLLED_BACK` 墓碑 `fdatasync`） | `[txnIdLen: uint16][txnId UTF-8][abortIfUnknown: byte (0\|1)]` |
| `TXN_METADATA_QUERY_RESPONSE` | `51` | Metadata → Gateway/Coordinator | 否 | `[found: byte (0\|1)]`；`found==1` 时附带标准 `TxnMetaCodec.encode(TxnMetaCommand)`（`REGISTER` 携带当前 `state`：`REGISTERED`/`PREPARED`/`COMMITTED`/`ROLLED_BACK`、`commitTS`、`primary`、`startTS`、`regionMutations`） |
| `TXN_METADATA_DECIDE_COMMIT` | `52` | Gateway/Coordinator → Metadata（同址 TSO 融合，第 2 轮 JFR 调优） | **是**（含 `tso.allocateOne()` + `txn-meta.log` `fdatasync`） | 标准 `TxnMetaCodec.encode(TxnMetaCommand.decideCommit(..., commitTS=0, regionMutations))`；严格要求 `type == PREPARE`，于 `MetadataRuntime` 侧分配单调 `commitTS` 后执行 WAL-before-Apply |
| `TXN_METADATA_DECIDE_COMMIT_RESPONSE` | `53` | Metadata → Gateway/Coordinator | 否 | `[commitTS: int64]`（8 字节大端序权威单调提交时间戳；失败返回 `ERROR`） |

### 3.2 跨 Region 2PC 新执行流（`4×` → `2×` 串行 `fdatasync`）

```text
Client MSET(k_r1, v1, k_r2, v2)
  │
  ├─ 1. startTS = InFlightTsoBatcher.nextTimestamp()            [0 fsync]
  │     (Presumed Abort: 跳过 metadata.register() — 省 1 RTT + 1 fdatasync!)
  │
  ├─ 2. Parallel prewrite(r1, r2)                               [0 fsync, 内存 LockTable]
  │     ├─ 若任一 Region 返回 CONFLICT 且锁已过期：
  │     │    经 TXN_METADATA_QUERY 查询权威状态 → 裁决前滚或回滚并有界重试（<= 1 次）
  │     └─ 若失败：并行 rollback(prepared)（Presumed Abort: 无需写 metadata.rollback!）→ 抛异常
  │
  ├─ 3. ★ metadata.decideCommitWithTso(txnId, primary, startTS, byRegion).join()
  │     └─ 同址 TSO 走融合 RPC TXN_METADATA_DECIDE_COMMIT（独立 TSO 时自动退化为先取 commitTS 再 TXN_METADATA）
  │        MetadataRuntime: 严格于 prewrite 后分配单调 commitTS + 严格 WAL-before-Apply!
  │        [fdatasync #1: txn-meta.log GroupCommit] → state.apply(PREPARED) → MetadataDecisionArchiver.recordDecision()
  │        (若遇已落盘 ROLLED_BACK 墓碑或磁盘故障直接 Fail-Closed 报错，由 catch 分支并行 rollback(prepared)!)
  │
  ├─ 4. ★ Parallel region.commit(r1, r2, commitTS, mutations, involvedRegions).join()
  │     └─ 各 Participant 严格 WAL-before-Apply (ADR-0395)!
  │        [fdatasync #2: RegionCommitLog TKCL v1 GroupCommit 并行落盘] → MvccStorageEngine 发布 + 释放锁
  │        (任一 Region 失败 → 不入队 AsyncFinalizer，抛异常；txn-meta 保留 PREPARED 供恢复补完!)
  │
  ├─ 5. AsyncTxnFinalizer.enqueue(txnId, commitTS)              [非阻塞 O(1) 入队，0 阻塞 RTT / 0 阻塞 fsync]
  │     └─ 后台单线程按 [50 ms 定时 | 满 512 笔] 聚合成 1 次 TXN_METADATA_COMMIT_BATCH RPC
  │        └─ MetadataRuntime: 单次 appendLogBatch GroupCommit fdatasync → 批量 state.apply(COMMITTED) 触发有界淘汰
  │
  └─ 6. ACK Client OK!  （总关键路径：仅 4 次串行 RTT + 2× 串行 fdatasync）
```

### 3.3 核心模块变更清单

1. **`TransactionMetadataService` & `TransactionMetadataState` & `TxnMetaCommand`**：
   - `TxnMetaCommand.decideCommit(txnId, primary, startTS, commitTS, regionMutations)`：返回 `Type.PREPARE` 携带完整变更集；
   - `TransactionMetadataState.apply(PREPARE)`：当 `!command.regionMutations().isEmpty()` 且条目不存在时直接写入 `State.PREPARED`（含完整 `primary`/`startTS`/`commitTS`/`regionMutations`）；若已存在或变更集为空则保持原 `update` 语义（空变更集遇未知 `txnId` 仍为 no-op）；
   - `TransactionMetadataService.decideCommit(...)` 与 `commitBatch(List<CommitEntry>)`：
     - 修正 `applyLocal(TxnMetaCommand)` 为严格 **WAL-before-Apply**（先 `appendLog` 落盘，再 `state.apply`）；
     - 新增 `applyLocalCommitBatch(List<CommitEntry>)`：在一次 `appendLogBatch` + 单次 GroupCommit `fdatasync` 中写入全部标准 `TxnMetaCommand.commit(txnId, commitTS)` 帧（100% 兼容 `readLog` 与既有日志格式！），落盘成功后批量更新 `state.apply` 进入终态并触发 `evictExcessTerminalEntries()`。
2. **`AsyncTxnFinalizer`（新建，`io.tieringkv.transaction.router`）**：
   - 有界队列 `maxPending = 16_384`、合批阈值 `maxBatchSize = 512`、刷批周期 `flushIntervalMs = 50`（首轮 `128 / 10 ms` 经 JFR 调优后将后台 `FileForce` 频次压降 `-82.7%`）；
   - 锁模型：仅使用 `ReentrantLock` + `Condition`（绝不使用 `synchronized` 包裹阻塞等待，保障 `jdk.VirtualThreadPinned = 0`）；
   - 失败重试：遇网络抖动 / `MetadataRuntime` 瞬时只读故障时将本批条目按序放回重试队列并执行有界退避（`50 ms → 2,000 ms`），记录可观测指标（`enqueued` / `flushedBatches` / `flushedEntries` / `retryCount` / `syncFallbackCount`）；
   - 满队背压：当 `pending >= maxPending` 时立即退化为**调用线程同步 finalize**，保证内存严格有界；
   - 优雅关闭：`drainAndClose(2_000 ms)` 在 `CoordinatorRuntime.close()` 中排空在途批次后关闭后台线程。
3. **`DistributedTxnRouter` & `CoordinatorRuntime` & `MetadataRuntime`**：
   - `DistributedTxnRouter` 新增 `Txn2PcOptions(boolean presumedAbort, boolean asyncFinalize)`（通过重载构造传入，旧 5 参/8 参/9 参构造 100% 源码与行为兼容，其中旧构造默认 `presumedAbort=true, asyncFinalize=false` 或按决策拍板配置；`CoordinatorRuntime` 默认使用解析后的 `Txn2PcOptions`）；
   - `DistributedTxnRouter.commit()` 在 `presumedAbort=true` 时跳过 `metadata.register()`，在 `prewrite` 全部成功并获取 `commitTS` 后调用 `metadata.decideCommit(...)`；失败时若 `!decisionDurable` 直接并行回滚 Participant（不发 `metadata.rollback`）；全部 Participant `commit` 成功后，若 `asyncFinalize=true` 且已注入 `AsyncTxnFinalizer` 则非阻塞入队，否则保持同步 `metadata.commit(...).join()`；
   - `MetadataRuntime` 注册 `TXN_METADATA_COMMIT_BATCH` 与 `TXN_METADATA_QUERY` 处理分支；
   - `CoordinatorRuntime` 接入 `AsyncTxnFinalizer` 与基于 `TXN_METADATA_QUERY` 的过期孤儿锁解析能力（`resolveExpiredLock(txnId, key, startTS)`）。
4. **双盘混沌覆盖升级（`RealContainerDiskChaosTest` & `.github/workflows/transaction-e2e.yml`）**：
   - 在 `block-device-chaos` Phase B（`participant-a:/data` 只读、`txn-meta` 健康）新增 **`crossRegionMsetMustFailUnderParticipantDiskFault`**，验证跨 Region 2PC 在 Participant 磁盘只读时严格 Fail-Closed 报错、不污染 MVCC 且不误触发 Async Finalize，恢复 `rw` 后可正常写入与恢复。

---

## 4. 一键回退开关与配置接入（Kill Switch & Rollback Plan）

严格遵循紧急覆写优先级：**显式编程构造参数（单测用） > CLI 参数 > JVM `-D` 系统属性 > 环境变量 > 默认值**：

| 配置维度 | CLI 参数（`TxnRuntimeMain`） | JVM 系统属性 | 环境变量 | 默认值 | 回退效果 |
| :--- | :--- | :--- | :--- | :---: | :--- |
| **Presumed Abort 开关** | `--presumed-abort=true\|false` | `-Dtiering.txn.presumed-abort=true\|false` | `TIERING_TXN_PRESUMED_ABORT` | `true` | 设为 `false` 立即退回 `REGISTER → PREWRITE → PREPARE` 传统 2PC |
| **异步批量 Finalize 开关** | `--async-finalize=true\|false` | `-Dtiering.txn.async-finalize=true\|false` | `TIERING_TXN_ASYNC_FINALIZE` | `true`（`CoordinatorRuntime`） | 设为 `false` 立即退回同步 `metadata.commit().join()` |

- **安全降级保障**：
  1. 非法布尔值（非 `true`/`false`）Fail-Closed 抛出 `IllegalArgumentException`；
  2. `txn-meta.log`、`TKCL v1`、`TKMD v1` 磁盘格式 **100% 字节级不变**，任何开关组合与历史存量数据/S3 PITR 归档无缝互读；
  3. 回退开关无需重启数据迁移或格式转换，秒级生效。

---

## 5. 证伪测试计划（Falsification Test Plan）

新增专项证伪测试集 `Wave10EPresumedAbortAndAsyncFinalizeTest`（覆盖 `tiering-cluster`）与双盘容器故障测试：

1. **Presumed Abort 原子决策与回滚证伪**：
   - 拦截 `MetadataRuntime` / proposer 验证正常跨 Region 2PC 仅产生 **`1` 次同步 `PREPARE`（含全量 `regionMutations`）**，**`0` 次 `REGISTER`**；
   - `prewrite` 冲突失败时验证 **`0` 次 `REGISTER`、`0` 次 `ROLLBACK`** 元数据写入，且已锁 Participant 全部释放锁、MVCC 零脏读；
   - `DECIDE_COMMIT` 之后崩溃重启（`TransactionMetadataService.recover` + `router.recover()`）：验证跨 Region 双边 100% 前滚提交、零丢数。
2. **`TransactionMetadataService.applyLocal` 严格 WAL-before-Apply 证伪（`ADR-0350`）**：
   - 注入落盘失败（只读文件 / 关闭通道 / 模拟 `ENOSPC`）执行 `applyLocal(decideCommit)`：断言抛出异常且**内存中 `state.get(txnId)` 为 `null`**（零幽灵 `PREPARED` 状态）。
3. **Async Finalize 合批、重试、背压与优雅停机证伪**：
   - 连续提交 `1,000` 笔跨 Region 2PC：断言客户端返回时 `COMMIT` 尚未阻塞关键路径，合批 RPC 次数远小于 `1,000`（如 `< 50` 批），且 `drainAndClose()` 后 `MetadataRuntime` 中全部条目收敛为 `COMMITTED`、`pending()` 为空且 `TransactionMetadataState.size() <= maxTerminalEntries`；
   - 注入 `MetadataRuntime` 临时故障（前 3 次 `COMMIT_BATCH` 返回 `ERROR` 后恢复）：断言 `AsyncTxnFinalizer` 自动重试成功、零静默丢失；
   - 队列满载背压测试（`maxPending = 8` + 阻塞下游）：断言超出上限时退化为同步 finalize，队列大小永不超界；
   - Participant 提交失败（`EROFS`）证伪：断言**绝不入队 `AsyncTxnFinalizer`**，`txn-meta` 保持 `PREPARED` 状态，Participant 恢复后 `router.recover()` 100% 补交成功。
4. **Presumed Abort 过期孤儿锁自愈与迟到 `DECIDE_COMMIT` 脑裂防护证伪（红线 1 & 2）**：
   - 模拟 Coordinator 在 `prewrite` 后、`DECIDE_COMMIT` 前崩溃：锁过 TTL 后经 `TXN_METADATA_QUERY(abortIfUnknown=true)` 在 `MetadataRuntime` 原子落盘 `ROLLED_BACK` 墓碑并返回 `ROLLED_BACK` → 自动回滚释放锁，后续同键写与 `Safe-TS BGSAVE` 100% 成功；
   - **迟到 `DECIDE_COMMIT` 脑裂证伪**：接上场景，卡顿 Coordinator 苏醒后对已写 `ROLLED_BACK` 墓碑的同一 `txnId` 再发 `DECIDE_COMMIT`（即使中间穿插 > 16,384 笔正常 `COMMITTED` 事务，或 `MetadataRuntime` 重启恢复后）→ 断言 `MetadataRuntime` **Fail-Closed 拒绝**且不产生任何部分提交；
   - **Async Finalize 崩溃重放不覆盖新版本证伪（红线 2）**：`T1` 在 r1/r2 完成提交后、异步 `COMMIT_BATCH` 发出前，`T2 (commitTs2 > commitTs1)` 覆写同一批键（覆盖 `T1` 仍在 `states` 与 `T1` 已被终态窗淘汰两种场景），随后模拟 Coordinator 崩溃并调用 `recover()` 重放 `PREPARED(T1)` → 断言双边最终值严格保持 `T2` 新值、MVCC 版本单调且 `RegionCommitLog` 无重复 `T1` 记录；
   - 模拟 Coordinator 在 `DECIDE_COMMIT` 写入 `MetadataRuntime` 后卡顿（锁过 TTL 但权威状态为 `PREPARED`）：经 `TXN_METADATA_QUERY(abortIfUnknown=true)` 查得 `PREPARED` → **绝不误回滚**，而是幂等前滚提交并发布双边可见值！
5. **S3 PITR 跨 Region 边界裁决与双盘容器混沌证伪**：
   - 在 Presumed Abort + Async Finalize 模式下执行跨 Region `MSET` + 仅归档半边 Region CommitLog，运行 `ClusterPitrRestorer`：断言经 `MetadataDecisionArchiver`（`PREPARE` 归档记录）100% 前滚重建缺失 Region，双边一致；
   - `RealContainerDiskChaosTest`：`txn-meta` 只读（Phase A）与 `participant-a` 只读（Phase B）均阻断跨 Region `MSET`（Fail-Closed），恢复 `rw` 后读写全绿；
   - 一键回退开关三级优先级解析测试（`CLI > -D > ENV > 默认`）与非法值 Fail-Closed 断言。

---

## 6. 定量 Go/No-Go 验收门禁与验证命令（Quantified Gate & Validation）

### 6.1 WSL2 原生 `ext4` 3 轮交替 A/B（`A1 → B1 → A2 → B2 → A3 → B3`）与 JDK 25 JFR 门禁

对照基线：`A = develop (Wave 10D @ 2239cc9a)` vs `B = feat/v7.1-wave10e-presumed-abort-async-finalize`（4 节点独立 JVM 真实环回 TCP：`MetadataRuntime` + `2× ParticipantRuntime (r1, r2)` + `GatewayRuntime`，`errors = 0`，报告归档至 `docs/benchmark/v7.1.0-wave10e-report.md`）：

| 验收场景（`c=16` / `c=64`） | 核心量化指标 | Go/No-Go 门禁 |
| :--- | :--- | :--- |
| **1. 跨 Region 2PC `MSET_2PC (c=16)`** | 吞吐、P50 / P99 / P99.9、`errors` | 吞吐 **`>= 2,400 ops/s`**（相对基线 `1,318.6` **`>= 1.82×`**），**P50 `<= 6.5 ms`**，`err = 0` |
| **2. 跨 Region 2PC 高并发扩展 `MSET_2PC (c=64)`** | 吞吐、P50 / P99、Metadata `fdatasync` 合并率 | 吞吐显著线性扩展（`>= 1.8×` 基线），`err = 0` |
| **3. 单 Region 1PC `SET_1R (c=16)` & 分布式 `GET (c=16)`** | 吞吐、P50 / P99 | **零回退**（`>= 98%` 基线），`err = 0` |
| **4. JDK 25 JFR 归因（第 3 轮 `A3` vs `B3`，全节点）** | `jdk.FileForce` 次数 / 耗时、`jdk.ObjectAllocationSample`、`jdk.VirtualThreadPinned` | Metadata `txn-meta.log` `FileForce` 次数/笔 **`-50%+`**，`REGISTER` 样本归零，全节点 **`VirtualThreadPinned = 0`** |

### 6.2 本地 WSL2 与远端 Linux CI 验证命令

```bash
# 1. WSL2 原生 ext4 单元测试、JaCoCo 与 SpotBugs High（0 bugs）
mvn -B -pl tiering-cluster -am -Dsurefire.excludedGroups=benchmark test
mvn -B -pl tiering-cluster -DskipTests test-compile jar:test-jar \
  com.github.spotbugs:spotbugs-maven-plugin:check -Dspotbugs.threshold=High -Dspotbugs.failOnError=true

# 2. 合并后远端 Linux CI 必须 26/26 全绿，重点核验：
#    - block-device-chaos（txn-meta 只读 + participant-a 只读双盘跨 Region 2PC Fail-Closed）
#    - jepsen-e2e / helm-cluster-pitr-kind-e2e / docker-compose-s3-e2e
#    - kernel-coverage-gate / spotbugs-high / security-scan
```
