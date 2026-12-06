# ADR-0376: 存储内核真一致物理快照（Wave 4 K3-1）

- **状态**：Accepted
- **日期**：2026-12-01
- **关联**：Wave 3C K1（`CLEAR_ALL` 屏障与 `Manifest` v2 `clearEpoch`）、Wave 4 S5（ADR-0374）、Wave 4 U1-b（ADR-0375）、后续 K3-2（WAL 连续归档）与 K3-3（PITR 离线恢复）

---

## 1. 背景与问题

原有 `PhysicalSnapshotCoordinator` 在 `BGSAVE` 中按顺序调用 `wal.flushAndForce() -> wal.checkpoint(memTable) -> cold.flushPending() -> vectorStore.checkpoint(file)`，存在 4 个结构性一致性与可靠性缺口：

1. **跨层时序撕裂**：热层（`MemTable` + WAL 位点）、冷层（`ColdStorageEngine` `pending` + SSTable）、向量索引分别落于不同逻辑时间点，并发写、迁移、`FLUSHALL` 或 Compaction 可造成跨切面错乱或旧冷键复活。
2. **向量双写路径覆盖不全**：除 `VectorIndexSyncStorageEngine` 走主存储的 Typed KV 向量外，`VECTOR.ADD / DEL / DROP`（`VectorCommand`）直写纯内存 `VectorCollectionRegistry`，不经 WAL/MemTable/Cold；同时向量落盘不能放在写屏障内阻塞热写。
3. **缺少独立不可变快照目录与原子提交**：原地覆盖 `checkpoint.bin` 与 `default.vidx` 无 `snapshot-manifest.json`（缺全文件 SHA-256 与 WAL 分片位点向量），快照中途 `kill -9` 易留半残状态。
4. **冷层 Pinning 缺启动自愈与并发清理隐患**：`ColdStorageEngine` 虽有 `readerPins` / `retiredReaders`，但缺少启动期孤儿 `.sst` 清扫（强杀重启后未入 `MANIFEST` 的旧表滞留磁盘），且 `cleanupRetiredLocked()` 在 Windows mmap 删除重试路径存在 `ArrayList` 并发修改隐患。

---

## 2. 决策

采用 **两阶段「微秒级逻辑切面屏障 + 屏障外异步零拷贝物化与原子提交」** 架构：

### 2.1 严格无环锁序与微秒写屏障（Phase 1，v6.6.0 Wave 5B-2 / P1-07 零磁盘 I/O 演进）
- 在 `WALManager.runUnderConsistentCutBarrierTimed(...)` 中沿既定 7 层单向 DAG 依次获取：
  `L1(backgroundTierLock.writeLock) -> L2(checkpointLock) -> L3(keyLocks[0..255]) -> L4(ColdStorageEngine.rwLock.writeLock) -> L5b(WALShard.shardLock 内存态短锁) -> L6(O(1) COW 标记 / VectorCollectionRegistry 集合管理锁)`
- **`L5a(ioLock) -> L5b(shardLock)` 分离与严格 FIFO 切面排空队列（v6.6.0 P1-07）**：
  - 将 `WALShard` 原单一 `shardLock` 拆分为磁盘 I/O 锁 `L5a(ioLock)` 与内存暂存/逻辑游标锁 `L5b(shardLock)`，全路径严格遵循 `L5a -> L5b` 单向序（永不反向升级）；
  - Phase 1 写屏障内调用 `WALShard.captureCutPositionNoIo()`，**仅持 `L5b`** 以 O(1) 零磁盘 I/O 将非空 `stageBuffer` 摘离入严格 FIFO `pendingFlushes` 队列，同时基于 `maxSegmentBytes` 精确预测跨段滚动（`rotateAfter`）并推进逻辑游标 `(stageBaseSeq, stageBaseOff)`，绝不触碰 `L5a` 或任何磁盘写/`fdatasync`/段滚动；
  - Phase 2 释放 `L3[0..255]` 后、在写入 `checkpoint.bin` / `snapshot-manifest.json` 之前，调用 `WALManager.flushPendingCutBuffersAndForce()` 仅持 `L5a` 按严格 FIFO 落盘、校验 `(expectedSeq, expectedStartOff)` 字节级一致、按需滚动并强制 `fdatasync`；所有后续慢路径写、周期刷盘、段滚动、`CLEAR_ALL` 屏障与优雅关闭均在写新数据前先排空 `pendingFlushes`，彻底杜绝切面后热写超车。
- 屏障内 **严禁任何磁盘 I/O、严禁全表遍历、严禁向量拷贝**，仅执行 4 项 O(1)/O(C)/O(S) 内存动作：
  1. 摘离各 WAL 分片 `stageBuffer` 入 FIFO 队列并采集精确位点 `WALPosition[]` 与 `committedClearEpoch`；
  2. `MemTable.beginSnapshot()`：记录 `cutVersion = version.current()` 与 `cutTimeMillis`，开启 COW `preImage` 预像记录；
  3. `ColdStorageEngine.acquireSnapshotPin()`：在 `rwLock.writeLock()` 下递增全部当前 `tables` 的 `readerPins`、浅拷贝 `pending.values()` 与 `clearEpoch` 返回 `ColdSnapshotPin`（不调用 `flushPending()`）；
  4. `VectorCollectionRegistry.beginSnapshot()`：持轻量 `registryLock` 捕获当前集合映射并对各 `VectorIndexStore` 开启 COW `preImage` 会话，防止与并发 `VECTOR.ADD / DROP` 竞态。
- 同步加固：`TieringReadStorageEngine.delete()` 与带 TTL `put()` 在存在 WAL 时纳入 `wal.withKeyLock(key)`（`L3 -> L4`），`VectorIndexSyncStorageEngine` 写/删同步纳入 `L3`，彻底消除热层与冷层/向量间的微秒竞态窗口。

### 2.2 `MemTable` 与 `VectorIndexStore` O(1) Copy-on-Write Pre-Image 切面
- **`MemTable.SnapshotSession`**：屏障外任何分段写（`put` / `applyBatch` / `applyRawBatch` / `delete` / `putTombstone` / `removePhysical*` / `expireIfMatches` / `clear`）在持段写锁修改前，若存在活跃快照且旧条目 `old.version() <= cutVersion`，则执行 `preImage.putIfAbsent(key, old)`。后台线程逐段扫描 `entry.version() <= cutVersion` 并以 `preImage` 为权威覆盖合并，按 `entry.isLive(cutTimeMillis)` 过滤（已核实 `CheckpointManager` 仅承载存活键，冷层墓碑由 `ColdSnapshotPin.pendingSnapshot` 完整保留）。
- **`VectorIndexStore` / `VectorCollectionRegistry` COW 会话**：`VectorStore` 底层为不可变 `Embedding` 的 `ConcurrentHashMap`，通过同构 `preImage`（`Optional<Embedding>`，空表示切面时不存在）在屏障外无锁物化每个集合的精确向量集并写出 `<collection>.tvif`。

### 2.3 SSTable Pinning、局部编号与启动孤儿清扫
- `ColdSnapshotPin` 持有期间，后台 Compaction 与并发 `FLUSHALL` 不受阻塞，被淘汰表因 `readerPins > 0` 进入 `retiredReaders` 延迟删除；快照优先以 `Files.createLink` 硬链接 `.sst`（跨分区/不支持时自动降级流式复制 + `force(true)`），释放 Pin 时立即触发 `cleanupRetiredLocked()`。
- 若 `pendingSnapshot` 非空，快照线程在临时目录内使用**快照局部编号** `localPendingId = max(pinnedTables.id) + 1`（无表时取 `1`）写出独立冷表并写入快照专属 `cold/MANIFEST`，**严禁推进活跃 `ColdStorageEngine.nextTableId`**。
- 修复 `ColdStorageEngine.cleanupRetiredLocked()` 迭代期递归 `add` 的 `ConcurrentModificationException` 隐患。
- `ColdStorageEngine` 构造加载权威 `MANIFEST` 后执行 `sweepOrphanSstablesOnStartup()`，清扫未入 `MANIFEST` 的孤儿 `.sst` 与 `.tmp` 文件，确保进程在 Pin 期间 `kill -9` 重启后 0 磁盘泄漏。

### 2.4 磁盘布局、原子提交协议与兼容策略
- 快照根目录 `<snapshotDir>`（默认 `<dataDir>/snapshots`），结构：
  - `LATEST`：原子指针文件，记录当前最新有效快照目录名；
  - `.tmp-<uuid>/`：进行中临时目录，启动期自动递归清扫；
  - `snap-<epochMillis>-<seq>/`：不可变已提交快照，内含 `checkpoint.bin`、可选 `META`（`shardCount > 1` 分片元文件）、`cold/MANIFEST` + `cold/*.sst`、`vector/*.tvif` 以及 `snapshot-manifest.json`（含 `formatVersion=1`、`clearEpoch`、`walPositions[]`、`barrierDurationMicros` 与全文件 `SHA-256`）。
- 6 步原子提交：写临时目录全部文件 -> 逐文件 `FileChannel.force(true)` -> 计算 SHA-256 写 `snapshot-manifest.json` + `force(true)` -> 逐层 `CheckpointManager.fsyncDirectory` -> 关闭全部句柄后 `Files.move(tmpDir, finalDir, ATOMIC_MOVE)`（Windows NTFS / Linux 均通过） -> `fsyncDirectory(snapshotDir)` + 原子更新 `LATEST`。
- **历史快照保留策略**：默认 `maxRetainedSnapshots = 5`（`<= 0` 不自动清理）。仅在 `LATEST` 原子更新并 `fsyncDirectory` **之后**清扫超限旧快照，硬性排除 `LATEST` 当前指向目录；旧快照删除失败仅记录 `WARN` 日志，不影响本次快照成功返回。
- **单机兼容双写（零二次物化）**：完成 `snapshots/snap-*` 提交后，直接复用已落盘的 `snap-*/checkpoint.bin`（及 `shardCount > 1` 时的 `META`）经 `.tmp -> force(true) -> ATOMIC_MOVE -> fsyncDirectory(walDir)` 同步至 `walDir/`，保证字节级完全一致，既有 `BGSAVE` / `LASTSAVE` / `INFO persistence` 与单机重启路径 100% 兼容。

---

## 3. 后果与边界

- **收益**：消除热/冷/向量跨层撕裂与并发 Compaction/FLUSHALL 竞态；写屏障停顿 `< 1ms`（典型 `< 50µs`）；快照自带全文件 SHA-256 与分片 WAL 位点向量，直接作为 K3-2/K3-3 基座。
- **代价**：快照进行期间若发生极高比例的热键原地覆盖，COW `preImage` 会暂存被覆盖键的切面旧值，快照结束后立即释放；常态无快照时开销为 0。
- **实现边界演进（`v6.6.0` Wave 5B-2 已彻底关闭 `P1-07`）**：`v6.5.2` 曾作为止损项在 `L3` 内调用 `WALShard.safeCheckpointPosition()` 刷出 `stageBuffer`（上限 `64 KiB`）；`v6.6.0` 已通过 `L5a(ioLock) -> L5b(shardLock)` 分离、严格 FIFO `pendingFlushes` 队列与 Phase 2 `flushPendingCutBuffersAndForce()` 彻底实现 `L3` 写屏障零磁盘 I/O，即使在 200ms 模拟慢盘及后台刷盘进行期间，`L3` 持锁耗时仍稳定在微秒级（实测 `56–127 µs`）。
- **非目标**：本 ADR 不包含 WAL 归档上传（K3-2）与 PITR 离线恢复 CLI / 控制台向导（K3-3）。
