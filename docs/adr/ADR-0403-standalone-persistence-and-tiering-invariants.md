# ADR-0403: 单机持久化、冷热分层不变量与 `TK` 命名空间隔离（v7.2.2 / Batch 1）

- **状态**：Accepted（Tech Lead 拍板 `GO: 1 / 1 / 1` + 2 条追加红线）
- **目标版本**：`v7.2.2`（Stage 1 · Batch 1）
- **基线分支**：`develop @ 532f92be`（`v7.2.1`）
- **实施分支**：`fix/v7.2.2-batch1-persistence-tiering-invariants`

---

## 1. Context & Verified Baseline（逐条源码实勘与去伪存真）

`v7.2.1` 已在 28 组云端全栈验证中证实常规单线程冷层红队 `21/21`、边界与二进制安全 `27/27` 及 `SIGTERM` 并发写 `6,231/6,231` 全部通过（见 `docs/benchmark/v7.2.1/08`、`13`、`14`）。本次对 Batch 1 全部 **12 项缺陷（4 P0 + 8 P1）** 逐条核对最新 `develop @ 532f92be` 源码，结果：**12/12 全部实锤存在（0 误报）**，收敛为 **3 组统一根因**，并提前排除了 5 条关键隐性约束。

### 1.1 逐条源码核验表

| 编号 | 级别 | 结论 | 精确源码位置 | 实锤根因与触发路径 |
| :--- | :---: | :---: | :--- | :--- |
| **`B1-P0-1`** | P0 | **实锤** | `RecoveryManager.java:183,190,198`<br>`MemTable.java:824`<br>`FlushManager.java:36-40`<br>`WALManager.java:1074-1089`<br>`CheckpointManager.java:90-103,241,248-261`<br>`Main.java:126-153` | WAL 重放 `DELETE`/已过期 `PUT` 仅写 `MemTable.putTombstone()`；且 `Main` 先 WAL 恢复后才打开 `ColdStorageEngine`。随后 `MemTable.iterator()` 过滤全部墓碑，`checkpoint.bin` 不落盘墓碑并推进/裁剪 WAL，**二次重启后冷层旧值复活**。另：`CheckpointManager.restore():253-254` 对已过期快照条目直接 `continue` 跳过，亦未写墓碑。 |
| **`B1-P0-2`** | P0 | **实锤** | `ConsistentSnapshotManager.java:369-382`<br>`PhysicalSnapshotCoordinator.java:200-216` | `ConsistentSnapshotManager` Step 2.7 先调用 `wal.syncCompatCheckpointIfNotOlder()` 覆写 `walDir/checkpoint.bin`；`PhysicalSnapshotCoordinator` 直到远程 `snapshotArchiver.archiveSnapshot()` 返回后才在 L215 调用 `cold.flushPending()`。窗口内崩溃将丢弃易失 `cold.pending` 或复活冷墓碑。 |
| **`B1-P0-3`** | P0 | **实锤** | `TieringReadStorageEngine.java:106-124`<br>`RecoveryManager.java:193`<br>`MemTable.java:882,996` | `SETEX`/`EXPIRE` 覆盖冷键时仅写易失 `cold.delete()`；崩溃重启重放 `PUT(ttl)` 后，到期触发 `MemTable.expireIfMatches()`（L882）或 `expireImmediately()`（L996）执行 `segment.list.remove(key)` 物理删热条目且无墓碑/冷删，`TieringReadStorageEngine.get()` 回退冷层**复活旧冷值**。 |
| **`B1-P0-4`** | P0 | **实锤** | `TypedValueCodec.java:17-55`<br>`VectorIndexSyncStorageEngine.java:90-103,312-320,340-354`<br>`AppendCommand.java:29-45`<br>`SetCommand.java:22-38`<br>`PitrRecoveryCoordinator.java:841` | 裸 String 与 `TK\x01..\x08` 复合类型共用命名空间：`SET`/`APPEND` 可写入非法 `TK\x08...`，`VectorIndexSyncStorageEngine.put()` 在 `delegate.put()` 已落盘 WAL 后调用 `MultiModelCodec.decodeVector()` 抛 `IllegalArgumentException`，且下次重启 `Main.java:220` 调用 `rehydrateFromStorage()` **必崩无法启动**；合法以 `TK\x01..\x08` 开头的二进制 String 亦被误判为复合类型。 |
| **`B1-P1-1`** | P1 | **实锤** | `TieringReadStorageEngine.java:109-118,344-347,400-416,487-497`<br>`WALStorageEngine.java:84-110,337-353,410-445` | 仅 `TieringReadStorageEngine.delete()` 接入了 `deleteWithPostApplyHook`；`getDelete()`（热/冷分支）、冷键 `expireAt(<=0)` 与 `copyUp()` 的 `cold.delete()` 均在 `wal.completeApply()` 释放低水位令牌**之后**执行，并发 `checkpoint` 可抢先推进位点裁剪 WAL。另 `putInternal(ttl)` / 热键 `expireAt` 在 `delegate` 写前调 `cold.delete()`，遇 `ENOSPC` 破坏 Fail-Closed。 |
| **`B1-P1-2`** | P1 | **实锤** | `WALManager.java:1066-1085`<br>`WALShard.java:1172-1193`<br>`WALReader.java:30` | `WALShard.safeCheckpointPosition()` 仅调用 `drainAllPendingAndStageHoldingBothLocks(true)` 写出 OS 页缓存而**未 `writer.force()`**；随后 `checkpoint.bin` 强刷落盘记录偏移 `O`，掉电后 WAL 物理尾回退至 `D < O`，`preallocate=false` 触发 `WALReader.skipNBytes(O)` `EOFException` 拒绝启动，`preallocate=true` 静默跳过 `[D, O)` 后续写。 |
| **`B1-P1-3`** | P1 | **实锤** | `ShardedRecoveryManager.java:65-68,83-88`<br>`WALManager.java:1016-1047` | 旧版单 WAL 升级与 `wal.shards` 重分片在 `recoverFrom()` 内即调用 `archiveLegacyRootLogs()` / `archiveOldShardDirs()` 搬走旧日志并改写 `META`，而新布局 `checkpoint(memTable)` 直到 L1046 才执行。中间崩溃/落盘失败将永久丢失旧 checkpoint 后的全部 WAL。 |
| **`B1-P1-4`** | P1 | **实锤** | `ShardedRecoveryManager.java:104,236-257,275`<br>`WALManager.java:86-90,948` | `FLUSHALL` 后若某分片已裁剪含 `CLEAR_ALL(E)` 的旧段，当 `checkpoint.bin` 缺失或损坏触发全量重放时，`computeCommittedClearEpoch()` 对各分片取交集得 `0L`，漏用磁盘持久化的 `clear.epoch`，导致未裁剪分片的清空前数据复活。 |
| **`B1-P1-5`** | P1 | **实锤** | `WalArchiver.java:147-171,289-319` | 存量实例（旧段 `1..K-1` 已被 checkpoint 裁剪）首次启用连续归档时，空归档库初始化水位为 `0`，`archiveNow()` 硬编码 `expectedSeq = 1`，遇到本地首段 `K > 1` 误判缺口 `break` 永久停摆，且 `archiveGuard` 冻结全部 WAL 裁剪致磁盘涨爆；重启时 `detectInitialArchivedWatermarks()` 亦硬编码从 `1` 起步。 |
| **`B1-P1-6`** | P1 | **实锤** | `WALManager.java:65,73,758-782,945,1088` | `committedCheckpointSequences` 仅记录段号 `sequence` 未记录 `offset`，同段内并发旧 `BGSAVE` 快照（`(1, 10KB)`）可回退覆盖较新 `FlushManager` checkpoint（`(1, 100KB)`）。 |
| **`B1-P1-7`** | P1 | **实锤** | `TieringReadStorageEngine.java:326-388,420-464`<br>`VectorIndexSyncStorageEngine.java:298` | `increment`/`append`/`getSet`/`getAndSetPreservingTtl`/`putIfAbsent`/`update`/`persist` 的 `copyUp` 与后续 RMW 分离在两次独立锁外窗口中，并发 `FlushManager` / `EvictionManager` / `MigrationScheduler` 可在窗口内移除热键或插队写表，造成 `PERSIST` 丢键或 `INCR`/`APPEND`/`HINCRBY` 丢旧值/TTL。 |
| **`B1-P1-8`** | P1 | **实锤** | `ShutdownManager.java:56-70`<br>`WALShard.java:846,1181` | `ShutdownManager.shutdown()` 仅 `catch (IOException)`，而 `wal.flushAndForce()` 与 `safeCheckpointPosition()` 抛出 unchecked `WalWriteException`（继承 `RuntimeException`），异常时直接穿透并跳过全部 `extraCloseables` 资源关闭。 |

---

## 2. Non-goals（本次严禁触碰范围）

- 严禁重构已验证零缺陷热路径核心：`RespEncodedBuf`、`DirectBufferPool`、`BlockCache`、`MvccStorageEngine`、`BoundedVirtualKeyExecutor`、`CompactionRateLimiter`、`SSTableReader`/`SSTableWriter` 磁盘格式。
- 严禁触碰 `src/main` 未接线集群原型：`RegionManager`、`SplitController`、`MergeController`、`RegionRaftMigrationManager`、`SlotMigrationManager`、`StreamingMigrator`、`RegionTransferManager`。
- 严禁越界处理 Batch 2 / Stage 3 问题（含 Prompt 1 冒烟新发现的 `SetFamilyCommand.sadd()` 返回总基数而非新增数问题，统一登记至 Batch 2 `ADR-0404` 复核）。
- 严禁引入新第三方依赖，严禁变更 WAL / SSTable v1-v2 / `checkpoint.bin` v1-v2 / `TKCL v1` / `TKML v1-v2` 持久化格式。

---

## 3. Invariants（系统不变量与追加红线）

1. **WAL-Before-Apply 与 `ENOSPC` Fail-Closed（`ADR-0350`）**：WAL 追加失败时绝不先污染 `MemTable` 或 `ColdStorageEngine`。
2. **冷热零复活与零丢数不变量**：任意 `DEL`/`GETDEL`/`EXPIRE<=0`/TTL 到期在跨重启/Flush/Checkpoint/BGSAVE 序列中绝不复活冷层旧值。
3. **严格 7 层无环锁序**：`L1(backgroundTierLock) -> L1.5(demotionLock) -> L2(checkpointLock) -> L3(keyLock[0..255]) -> L4(ColdStorageEngine.rwStripes[0..15]) -> L5a(WALShard.ioLock) -> L5b(WALShard.shardLock) -> inFlightLock`，以及 `L3 -> MemTable.segment.lock`。
4. **Tech Lead 追加红线 1（`B1-P0-4` 偏移量对齐）**：`SETRANGE`、`GETRANGE`、`STRLEN`、`APPEND`、`SETBIT`/`GETBIT`/`BITCOUNT`/`BITPOS`/`BITOP` 对已转义的 `TK\x00` 键必须**先 `decodeString` 再算逻辑长度/offset/bit 索引，改完后再 `encodeString` 写回**，并补写对 `TK\x01abc` 执行 `SETRANGE`/`GETRANGE`/`STRLEN` 的证伪单测。
5. **Tech Lead 追加红线 2（`B1-P0-3` 锁重入安全）**：`MemTable.expireIfMatches()` 释放 `segment.lock` 后调 `reconciler.onExpired()` 获取的 `L3(keyLock)` 必须为同线程可重入锁（`ReentrantLock`）且绝不在持有 `L4`/`L5` 锁的调用栈内触发。
6. **测试不可弱化**：保留既有 `WaveADataIntegrityFalsificationTest.p1_06` 与 `TypedValueCodecTest` 全部断言。

---

## 4. Approved Decisions（已拍板 `1 / 1 / 1`）

1. **`B1-P0-4` → 选项 1**：透明 `TK\x00` 裸串转义（99.9999% 常规 String 与 Wave 11C 冷零拷贝读 0 额外分配、0 格式破坏）+ `VectorIndexSyncStorageEngine`/`PitrRecoveryCoordinator` 防崩兜底。
2. **`B1-P0-1` → 选项 1**：冷层墓碑落地对账（启动对账 + `beforeCheckpointHook` 在 `cold.flushPending()` 前同步 `MemTable` 墓碑 + `CheckpointManager.restore()` 过期写墓碑，`checkpoint.bin` v1/v2 零格式变更）。
3. **`B1-P1-7` → 选项 1**：消除中间 `copyUp` 二次写入，全部冷 RMW 收口进单一 `L3(keyLock)` + `WALStorageEngine` 通用 `postApply` 钩子（零 AB-BA 死锁、前台零阻塞、冷 RMW WAL 减半）。

---

## 5. Detailed Design（3 大主题）

### 主题 A：墓碑与冷层持久统一边界（`B1-P0-1` / `B1-P0-2` / `B1-P0-3` / `B1-P1-1`）
- `MemTable` 新增 `forEachTombstoneOrExpiredKey(Consumer<byte[]>)`、`forEachLiveTtlKey(Consumer<byte[]>)`、`removeTombstoneIfVersion(byte[], long)` 与可选 `ColdExpiryReconciler`（仅当 `hasColdData()` 为 `true` 时在段锁内写版本墓碑释放值内存、释放段锁后走可重入 `L3 -> cold.delete -> removeTombstoneIfVersion`）。
- `CheckpointManager.restore()` 对 `remaining <= 0` 的已过期条目改为 `memTable.putTombstone(entry.key())`。
- `ColdTombstoneReconciler` 统一提供启动恢复对账（墓碑/已过期/带 TTL 存活键若冷层存在则 `cold.delete`）与 checkpoint 前对账（同步墓碑/已过期键至 `cold.delete` 再 `cold.flushPending()`），接线至 `Main`、`TieringController`、`FlushManager` 与 `ConsistentSnapshotManager` Step 2.7（严格先于 `wal.syncCompatCheckpointIfNotOlder()`）。
- `WALStorageEngine` 将 `pendingPostDelete` 泛化为可重入一次性 `pendingPostApply`（`runWithPostApplyHook`），将 `TieringReadStorageEngine` 全部冷删动作纳入 WAL `completeApply` 令牌边界内（且严格位于 WAL + MemTable 之后保障 `ENOSPC` Fail-Closed）。

### 主题 B：WAL 持久、两阶段重分片、`clear.epoch`、归档锚点、二元组位点与停机加固（`B1-P1-2` ~ `B1-P1-6`、`B1-P1-8`）
- `WALShard.safeCheckpointPosition()` 在释放 `L5b` 后仅持 `L5a` 执行 `drainPendingFlushesUnderIoLock()` + `writer.force()`，再采集 `inFlight.lowWatermark`。
- `ShardedRecoveryManager` + `WALManager.recoverFrom()` 升级为两阶段 Checkpoint-Before-Archive（先落盘新 `shardCount` 的 `checkpoint.bin` 原子提交点，再搬迁旧日志/旧分片目录并写新 `META`；半程崩溃重启幂等收口）。
- `ShardedRecoveryManager` 协同 `clear.epoch`：当持久化 `persistedEpoch > 0` 且至少一个分片在 `startPositions` 后仍保留 `CLEAR_ALL(persistedEpoch)` 时触发屏障清空并按分片推进重放起点，绝不误清正常 post-`FLUSHALL` 有效 `checkpoint.bin`。
- `WalArchiver` 引入可选远端锚点 `wal/shard-XX/baseline.meta.json`：仅在远端空归档且本地最小段号 `> 1` 时建立锚点起步，100% 兼容 `p1_06` 缺口拦截断言。
- `WALManager.syncCompatCheckpointIfNotOlder` 升级为 `(sequence, offset)` 二元组比较。
- `ShutdownManager` 捕获 `IOException | RuntimeException` 并将全部 `extraCloseables` 关闭收口于 `finally`。

### 主题 C：无死锁单 `L3` 冷 RMW 与 `TK\x00` 透明字符串隔离（`B1-P1-7` / `B1-P0-4`）
- `TieringReadStorageEngine` 将 `increment`/`append`/`getSet`/`getAndSetPreservingTtl`/`putIfAbsent`/`update`/`persist`/`expireAt`/`getDelete` 收口为单次 `L3` 直接读冷算终态 + `runWithPostApplyHook(cold.delete)`。
- `TypedValueCodec` 新增 `encodeString`/`decodeString`/`isEscapedString`（`TK\x00` 转义，普通串零分配；Wave 11C `COLD_RESP_COPIER`/`InlineGetBridge` 原地 `offset + 3, length - 3` 零拷贝直写），覆盖全部 String 读写与位/偏移命令（严守红线 1），并加固 `VectorIndexSyncStorageEngine` 与 `PitrRecoveryCoordinator` 容错非法 `VECTOR` 载荷。

---

## 6. Kill Switch & Rollback Plan

- 零磁盘/线协议格式变更，所有历史数据无需迁移即可平滑升级或回退。
- `TypedValueCodec` 转义保留 `-Dtieringkv.codec.string-escape=true|false` / `TIERING_CODEC_STRING_ESCAPE`（默认 `true`），解码侧始终双向兼容。

---

## 7. Verification & Go/No-Go Gate

- 4 个原子提交均按 Red → Green 落实证伪单测，并补写随机操作序列 vs 内存参考模型差分属性测试 `Batch1TieringStateMachineDifferentialTest`。
- 本地 WSL2 4 核心模块全量非基准单测 + `SpotBugs High (0 bugs)` + `JaCoCo 4/4` + `wsl-ab-jfr-bench` 吞吐无回退与 `VirtualThreadPinned = 0` + `./scripts/cloud-gate.sh --quick --stage=batch1` 全绿 + 远端 Linux CI **26/26 全绿**。
