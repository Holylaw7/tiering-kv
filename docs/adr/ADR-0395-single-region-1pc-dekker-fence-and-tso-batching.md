# ADR-0395: Wave 10B — 单 Region 1PC 快路径、Dekker Safe-TS 栅栏、WAL-before-Apply 与 TSO 在途合批

- **状态**：Accepted（`v7.1.0` · Wave 10B）
- **前置**：[ADR-0394](ADR-0394-cluster-hardening-2pc-parallel-and-fdatasync.md)（Wave 10A 集群止血、有界高并发与并行 2PC）、[ADR-0386](ADR-0386-cluster-safe-ts-snapshot-and-s3-manifest.md)（Safe-TS 一致快照与外部一致性）、[ADR-0387](ADR-0387-region-commit-log-and-cluster-pitr-restore.md)（`RegionCommitLog` `TKCL v1` 与 PITR）、[ADR-0350](ADR-0350-container-level-disk-fault-injection.md)（容器级磁盘故障 Fail-Closed）

---

## 1. 背景与瓶颈分析

Wave 10A（`ADR-0394`）消除 2 次冗余 `LIFECYCLE` 落盘、解堵 Gateway 8 线程瓶颈并升级 `FileChannel.force(false)` 后，4 节点单 Region `SET c=16` 已提升至 `1,277 ops/s`（P50 `12.1 ms`），但单键/单分片写仍需走完 **7 次网络 RTT + 4 次串行 `fsync`**（2× `TXN_TSO` + 3× `TXN_METADATA` `REGISTER/PREPARE/COMMIT` + `TXN_PREWRITE` + `TXN_COMMIT`）。

本 ADR 引入工业界标杆方案（对标 TiKV 1PC + PD 在途 TSO 合批），在不牺牲任何并发互斥、快照一致、S3 PITR 兼容与 `ADR-0350` 故障闭环的前提下，将单 Region 写路径压缩至 **2 次 RTT（TSO 批合 + `TXN_COMMIT_1PC`）+ 1 次 `RegionCommitLog` GroupCommit `fdatasync`**。

---

## 2. 核心架构与三条不可逾越红线

### 2.1 新增 RPC 协议与一键回退开关
- **`RpcMessageType`**：
  - `TXN_COMMIT_1PC(44)` / `TXN_COMMIT_1PC_RESPONSE(45)`（`idempotent=false`，归属 `txn()` 路由，在 `MultiRaftEndpoint.handleAsync` 中卸载至 `blockingRpcExecutor` 严禁阻塞 Netty EventLoop）；
  - `TXN_TSO_BATCH(46)` / `TXN_TSO_BATCH_RESPONSE(47)`（请求体 `4B count`，响应体 `12B (baseTs, count)`）。
- **`TxnMessages`**：
  - 末尾追加 `Status.STALE_TS_RETRY`（保持 `0..3` 存量枚举序不变）；
  - 新增 `Commit1Pc(txnId, ts, regionEpoch, mutations)`（预留 `regionEpoch` 供后续 Multi-Raft 校验）。
- **一键回退开关（`tiering.txn.one-phase-commit`）**：
  - 支持 CLI `--one-phase-commit=true|false` → 环境变量 `TIERING_TXN_ONE_PHASE_COMMIT` → 系统属性 `-Dtiering.txn.one-phase-commit` 三级解析，默认 `true`；关闭后 `CoordinatorStorageEngine` 立即无缝回落完整 2PC。
  - 显式调用 `DistributedTxnRouter.begin() + commit(txn)` 仍保持 2PC 契约（确保既有 2PC 恢复与 `RealDiskChaosTest` 零破坏）。

### 2.2 红线 ①：`maxCheckpointSafeTs` Dekker 栅栏 + Gateway 最多 3 次 `STALE_TS_RETRY`
在 1PC 下，Gateway 先从 TSO 取得 `ts` 再发送 `TXN_COMMIT_1PC(ts)`。若在 RPC 在途期间 `BGSAVE` 分配 `safeTs > ts` 并扫描空 `LockTable` 落盘，随后 `1PC(ts)` 写入 `RegionCommitLog`，重启/PITR 重放会因 `commitTS <= safeTs` 跳过该记录导致静默丢数。

通过零额外 RTT 的 **Dekker 双向内存栅栏** 彻底根治：
1. **`TransactionParticipant.checkpoint(safeTs)`**：在 `safeTs < Long.MAX_VALUE` 时，**先**原子推进 `maxCheckpointSafeTs.accumulateAndGet(safeTs, Math::max)`，**再**等待 `LockTable` 中全部 `startTS <= safeTs` 的锁排空（覆盖 2PC 与在途 1PC 锁），**后**执行 `engine.scan(..., safeTs)`；
2. **`TransactionParticipant.commit1pc(req)`**：**先**按 key 无符号字典序加齐全部 `LockTable` 排他锁（`startTS = req.ts`，与并发跨 Region 2PC 严格互斥、无 ABBA 死锁），**再**读取 `long fence = maxCheckpointSafeTs.get()`；若 `req.ts <= fence`，立即释放本批锁并返回 `Status.STALE_TS_RETRY`（不落盘、不改 MVCC）；
3. **Gateway 有界重试**：`DistributedTxnRouter.commitSingleRegion1pc` 收到 `STALE_TS_RETRY` 时重新从 TSO 申请新 `ts' > fence` 重试，**最多重试 3 次（`MAX_STALE_TS_RETRIES = 3`）**，超限明确抛出 `TxnRpcException`，杜绝异常无限自旋。

### 2.3 红线 ②：严格 WAL-before-Apply（1PC 与 2PC 同步修正）
- **1PC `commit1pc` 执行序**：幂等校验 → 按键排序去重 → 获取全部 `LockTable` 锁 → Dekker `maxCheckpointSafeTs` 栅栏校验 → `ConflictDetector` 写写冲突校验 → **持锁期间先调用 `commitLogListener.onCommit(...)`（`RegionCommitLog` GroupCommit `fdatasync` 落盘）** → 成功后再写 `MvccStorageEngine.putVersion`、推进 `maxCommittedTs`、记录有界 `COMMITTED` 终态 → `finally` 释放全部 `LockTable` 锁。
- **2PC `commitLocked` 同步修正**：先筛出本事务持有锁的 `lockedMutations` → **持锁期间先调用 `commitLogListener.onCommit(...)` 落盘** → 成功后再执行 `CommitExecutor.commit(...)` 发布 MVCC 并释放锁。
- **Fail-Closed 保障**：无论 1PC 还是 2PC，只要 `RegionCommitLog` 抛出 `IOException`（`ENOSPC`/`EROFS`），内存 `MvccStorageEngine` 绝不被污染（零幽灵读）。
- **S3 PITR 兼容**：1PC 写入标准 `TKCL v1`（`involvedRegions = [regionId]`，`startTS = commitTS = ts`），与 [ClusterPitrRestorer](../../tiering-cluster/src/main/java/io/tieringkv/runtime/ClusterPitrRestorer.java) 单 Region 直通规则 100% 字节级兼容。

### 2.4 Gateway 在途 TSO 合批（`TXN_TSO_BATCH(K)`，零客户端预取）
- `MetadataRuntime.PersistentTsoAllocator.allocateBatch(count)` 一次分配严格连续区间 `[base, base + count - 1]`，并在区间上界触及 `persistedCeiling` 前持久化新窗口。
- `CoordinatorRuntime` 内置 Leader-Follower 在途合批器 `InFlightTsoBatcher`：仅合并**同一时刻已在等待的 `K` 个并发调用**为 1 次 `TXN_TSO_BATCH(K)` RPC（`K == 1` 保持 `TXN_TSO` 兼容），收到响应后立即全部分发给当前等待者、**本地缓存保留 0 个时间戳**，100% 严守 `ADR-0386` 外部一致性同时将 TSO RPC 频率降低 `K×`。

### 2.5 红线 ③：`block-device-chaos` 双磁盘故障闭环
- `deploy/docker-compose.transaction.yml` 为 `participant-a` / `participant-b` 新增可选块设备挂载插值（`${TIERINGKV_PARTICIPANT_A_BLOCK_MOUNT:-txn-participant-a}:/data` 等，缺省保持命名卷 100% 兼容）；
- `RealContainerDiskChaosTest` 新增 `crossRegionMsetMustFailUnderDiskFault`（校验 `txn-meta` 故障阻断跨 Region 2PC）与 `singleRegion1pcSetMustFailUnderParticipantDiskFault`（校验 `participant-a` 故障阻断单 Region 1PC）；
- `.github/workflows/transaction-e2e.yml` 的 `block-device-chaos` 依次执行 `txn-meta`（2PC + TSO）与 `participant-a`（1PC）双阶段真实块设备只读故障注入与恢复验收。

---

## 3. Go/No-Go 验收门禁
- 证伪测试：并发 1PC × 跨 Region 2PC 同键互斥（0 脏写/0 死锁）、1PC × `BGSAVE` 连续 50 次 Safe-TS 极限竞态 + 离线 `ClusterPitrRestorer` 100% 零丢数、`STALE_TS_RETRY` 超 3 次有界失败、1PC/2PC 落盘 `IOException` 零幽灵读、TSO 在途合批严格单调无预取、一键回退开关生效；
- 真机 WSL2 `ext4` 3 轮交替 A/B（`c=16`，`errors = 0`）：
  - 单 Region `SET` **`>= 2,500 ops/s`**（相对 `v7.0.2` 基线 **`>= 9×`**，P50 **`<= 8 ms`**）；
  - 分布式 `GET` 零回退（`>= 98%` 基线）。
