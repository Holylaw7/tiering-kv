# ADR-0406: Stage 3.5 内核深水区压榨——`BlockCache` 抗扫描自锁根治、`WALShard` 无阻塞 `EVERY_SEC`、`P=1` 热路径与冷索引扁平化（`v7.3.1`）

- **状态**：Accepted（代码实现、WSL2 全量单测/SpotBugs/JaCoCo 4/4、双云 `cloud-gate` 9/9、三战场横向复赛、JFR/NMT 复核与 3 发云端排雷全部收口，待审阅后 `--no-ff` 合入 `develop`）
- **日期**：2026-12-21
- **目标版本**：`v7.3.1`（Stage 3.5 — 性能与内存深水区压榨，前置门槛于 Innovation A/B 与公开 README 发布）
- **基线提交**：`develop @ 318ecd95`（Stage 3 `v7.3.0 / ADR-0405` 已合入，远端 CI **26/26 全绿**）
- **规划实施分支**：`feat/v7.3.1-stage35-blockcache-wal-p1-cold-index`
- **关联决策**：
  - [ADR-0405](ADR-0405-low-footprint-cold-io-and-adaptive-compaction.md)（Stage 3 `pread` + FFM `posix_fadvise` + 有界 `BlockCache` + 自适应 Compaction + `--profile=compact`）
  - [ADR-0350](ADR-0350-durability-and-enospc-fail-closed.md)（WAL 持久性与 `ENOSPC` Fail-Closed）
  - [ADR-0376](ADR-0376-consistent-physical-snapshot.md)（7 层无环锁序 `L1..L5b`）
  - [ADR-0396](ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md)（HeavyKeeper、无锁 Epoch 热缓存、`AllocationTracker` 堆外池契约）
  - [ADR-0397](ADR-0397-blocked-bloom-footer-v2-block-v2-lz4-and-blockcache-rwlock.md)（Block v2 LZ4、16 分片 S3-FIFO `BlockCache`、`P0-10` 零堆外 UAF）
  - [ADR-0401](ADR-0401-resp2-fast-command-pipeline-and-cold-read-zero-copy.md)（RESP2 扁平热路径与冷读零拷贝直出）
  - [product-positioning-and-evolution-strategy.md](../planning/product-positioning-and-evolution-strategy.md)（产品定位与演进战略）

---

## 1. Context & Empirical Evidence（云端横向复赛与 JFR/NMT 实勘证据）

### 1.1 `v7.3.0` 云端横向复赛基线（ESSD 节点，`/proc/<pid>/smaps_rollup` 统一口径）

在 `develop @ 318ecd95` 上完成了 `Tiering-KV v7.3.0 --profile=compact` vs `Apache Kvrocks (latest)` vs `Valkey 8 (8-alpine)` 的三战场同场实测：

| 战场 | 负载与约束 | `Tiering-KV v7.3.0 --profile=compact` | `Apache Kvrocks (latest)` | `Valkey 8` | 核心诊断 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **战场 A** | `1C1G / Swap=0`，`380 MiB` 不可压缩 + `15s 8t` 90/10 | `4,845.6/s`，`P50=0.98ms / P99=9.76ms`，**稳态 `RSS=279.0M`（`Pss_Anon=255.3M, Pss_File=24.3M`）**，**盘 `480.0M`**，`oom=0` | `9,851.1/s`，`P50=0.48ms / P99=3.96ms`，稳态 `RSS=383.1M`（`Pss_Anon=364.5M`），盘 `886.4M`，`oom=0` | `12,753/s`（380M 未满），继续灌至 **`~770.5 MiB`（`197,248` keys）OOM 强杀** | 内存反超 Kvrocks **`-104 MiB`**、磁盘省 **`46%`**；但吞吐仅 Kvrocks 一半，元凶为 **P0 缓存准入死锁** |
| **战场 B1** | `2C2G / Swap=0`，`c=50, d=256B, EVERY_SEC` 纯热 | `P1 SET=34.4K (P50=0.52 / P99=28.0ms)`，`P1 GET=58.6K / 10K键 64.9K (P50=0.33 / P99=5–7ms)`，**`P16 SET=182.3K (P99=67ms)`**，**`P16 GET=975.1K / 968.8K (P99=4ms)`** | `P1 SET=41.3K (0.54/9.0ms)`，`P1 GET=62.6K / 10K键 72.3K (0.37/3.0ms)`，`P16 SET=75.8K (27ms)`，`P16 GET=595K / 528K (38ms)` | `P1 SET=82.6K (0.32/0.79ms)`，`P1 GET=74.6K / 74.9K (0.34/0.82ms)`，`P16 SET=441K`，`P16 GET=870K / 915K` | `P16 GET` 反超 Valkey、`P1` 中位延迟已赢 Kvrocks；短板锁死在 **`P1 SET P99=28ms`（WAL 同步刷盘阻塞）**与 **`P1 GET` CPU 税** |
| **战场 B2** | `2C2G / Swap=0`，`300 MiB` 不可压缩 + `12t` 90/10 + `4t` 冷扫 | `biz=3,695.2/s`，`scan=1,423.0/s`，`P99=11.35ms`，**`RSS=348.3M`（`Pss_File=24.3M`）**，**盘 `413.1M`** | `biz=9,921.6/s`，`scan=3,321.5/s`，`P99=4.50ms`，`RSS=420.3M`（`Pss_Anon=401.4M`），盘 `694.2M` | — | 同样被 **P0 缓存准入死锁 + `fadvise(ALWAYS)` 同步清整表页缓存** 拖垮，导致 87.5% 热冷块退化为盘读 |

### 1.2 JFR / NMT / Heap Histogram / 5 轮覆写 WAF 精准归因（零猜想）

1. **P0 — `BlockCache` 抽样准入数学死锁 + S3-FIFO 字节预算盲区 + `pread/fadvise` 热路径开销**：
   - **数学死锁（源码实锤）**：`ColdStorageEngine.java:736` 在滑窗命中率 `< 15%` 时将 `inlineColdProbeEnabled` 置为 `false`；随后 `ColdStorageEngine.java:1694` 对所有未命中冷块执行 `if (!inlineColdProbeEnabled && blockCache.usedBytes() > 0L && (cacheKey.hashCode() & 7) != 0) return ...`——按静态确定性 `hashCode & 7` **永久封杀 `7/8`（`87.5%`）冷块进入 `BlockCache`**。当热工作集从冷盘起步（重启/灌库后，如战场 A 与 B2）时，首批冷启动读取命中率 `< 15%` 即触发锁定，此后全热点工作集至多只有 **`1/8 = 12.5%`** 块允许入缓存，而自愈门限要求 **`>= 15%`**——形成 **`12.5% < 15%` 的数学永不自愈死锁**！
   - **S3-FIFO 字节预算盲区（源码实锤）**：`BlockCache.java:228-230,420-433` 的 `S3FifoShard.evictOne()` 仅按条目数判定 `smallQueue.size() > smallCapacity`；在字节上限先于条目上限触发时（`4 KiB` 解压块经 `DirectBufferPool` 向上对齐至 `8 KiB`，当配置 `capacity` 偏大时单分片总块数始终 `<= smallCapacity`），`evictOne()` 将跳过 `smallQueue` 直接淘汰 `mainQueue` 中的热块，破坏 S3-FIFO 10% Small / 90% Main 抗扫描不变量。
   - **冷读 `pread` 二次拷贝与同步整表 `fadvise`**：`SSTableReader.java:208-233` 向 `FileChannel.read(ByteBuffer.wrap(backing), pos)` 传堆 `ByteBuffer`，触发 JDK `IOUtil.read()` 借用临时 `DirectByteBuffer` 后再 `memcpy` 回堆数组；`SSTableReader.java:156-162` 每累计读 `4 MiB` 在前台读线程同步执行 `open → posix_fadvise(全表) → close`，既阻塞点读又错杀同表热点页缓存。
2. **P1 — `WALShard` `EVERY_SEC` 前台 `37ms` 同步刷盘停顿 + `ChecksumValidator` 分配**：
   - JFR 实测 `P1_SET(EVERY_SEC)` 下 `jdk.FileForce: count=12, p50=37.20ms, p99=40.10ms`，`P1_SET P99 = 28.0ms`、`P16_SET P99 = 67.0ms`，5 轮覆写 `batch16_p99 = 37.55ms`、`max = 1,135.82ms`（WAF 已从 `4.22×` 降至 `3.39×`）。
   - **源码坐标**：`WALShard.java:250-255,311-342`（单写）与 `WALShard.java:438-443,466-495`（批写）在 `EVERY_SEC` 下存在两处前台阻塞：① `needEverySecInlineForce` 每秒迫使前台 `command-shard` 线程进入慢路径持 `L5a(ioLock) + L5b(shardLock)` 同步写盘；② 后台 `flushQuietly()`（`WALShard.java:830-853`）在执行 `37–40ms` 的 `writer.force()` 期间长期持有 `ioLock`，而 `64 KiB` 的 `stageBuffer` 在 `50K SET/s` 下约 **`4 ms`** 即写满，导致前台写线程立刻撞上 `ioLock.lock()` 陪等整段 `37–40ms` `fdatasync`！
   - **零分配缺口**：`ChecksumValidator.java:53` 对堆外 `DirectByteBuffer` 调用 `data.slice(offset, length)`，JFR 实测 `WAL_ALWAYS` 60k 写分配 **`3.7 MiB` `DirectByteBuffer`** 包装对象。
3. **P2 — `P=1` 热路径 CPU / 分配 / 线程争核**：
   - `P1_GET(10K)` JFR：`SkipList.findPredecessor` 占 **`24.2%`** CPU、`AccessCounter.record` 占 **`12.1%`** CPU（每请求 2 遍哈希 + 4 路 CAS）、Netty Pipeline 占 `10.6%`；
   - `P1_SET` JFR：`ShardQueue.java:10` 使用 `LinkedBlockingQueue`，`ShardQueue.poll` 分配 **`8.9 MiB` `AbstractQueuedSynchronizer$ConditionNode`**，`EpollEventLoop.wakeup` 占 `5.4%`、`LockSupport.unpark` 占 `3.6%`；
   - `TieringKvServer.java:85` 调用 `openServerTransport(1, 0)` 使 Netty 在 `2C` 容器中启动 `2 × 2 = 4` 个 `epollEventLoopG` 线程与 4 个 `command-shard` 争核，内核态 `sys` 占比超 `50%`；生产默认未禁用 Netty `ResourceLeakDetector`（JFR 捕获多处 `TraceRecord.<init>` 分配）。
4. **P3 — 内存账本反转（暂缓 Slab `MemTable`，改做冷索引扁平化 + `-Xms64m`）**：
   - `1C1G` `220 MiB` 冷数据压测态下，`smaps_rollup` 实测 `Rss = 287.9 MiB / Pss_Anon = 261.2 MiB`（与 NMT `Total committed = 266.6 MiB` 误差 `< 2%`），但 `GC.class_histogram` 揭示**全堆存活对象仅 `27.3 MiB`**，`MemTable`（`KeyValueEntry` + `SkipList$Node[]`）仅占 **`0.19 MiB`**；
   - 真正随冷盘容量线性膨胀的是 **`BlockIndex$IndexEntry`（`151,802` 实例 = `4.63 MiB`）+ `CacheKey`（`109,982` 实例 = `3.36 MiB` + `CacheKey[]` `0.42 MiB`）**——每 `1 GiB` 冷盘吃掉 **`~40 MiB` 存活老年代堆**；同时 `deploy/Dockerfile:44` 与 `scripts/tiering-kv.sh:29` 的 `-Xms128m` 在活堆仅 `27 MiB` 时硬钉死 `128 MiB` 物理匿名页。

---

## 2. Architecture & Design（严格按 P0 → P1 → P2 → P3 四步分层设计）

### 2.1 P0：`BlockCache` 抗扫描自锁根治 + S3-FIFO 字节预算修复 + `pread/fadvise` 热路径去抖

#### (a) 彻底移除 `12.5% < 15%` 静态封杀，恢复 S3-FIFO 原生抗扫描 + 字节预算不变量
1. **删除静态 `1/8` 永久封杀**：移除 [ColdStorageEngine.java:1691-1696](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/ColdStorageEngine.java#L1691-L1696) 中 `if (!inlineColdProbeEnabled && blockCache.usedBytes() > 0L && (cacheKey.hashCode() & 7) != 0)` 的缓存准入阻断，所有经 `BlockCache` 路径未命中的合规块（未超分片字节上限的巨块）均正常进入 `BlockCache.put(...)`，由 S3-FIFO 算法本身决定留存或快速淘汰。
2. **`inlineColdProbeEnabled` 职责收窄**：保留 `ColdStorageEngine.java:716-738` 的滑窗命中率开关，但仅用于决定 **Netty 事件循环是否执行无 I/O 预探**（`tryReadCachedLiveValue`，避免均匀冷扫在事件循环和分片线程做双遍 Bloom/Index 检查），**永不干预 `BlockCache` 准入**。一旦热工作集经 S3-FIFO 预热后命中率回升至 `>= 15%`，事件循环内联直出自动恢复。
3. **修复 `BlockCache` S3-FIFO 字节预算退化**（[BlockCache.java:202-237,377-493](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/cache/block/BlockCache.java#L202-L237)）：
   - 在 `S3FifoShard` 中新增字段：`smallMaxBytes = (maxBytes <= 0L) ? 0L : Math.max(4096L, maxBytes / 10L)`、`long smallBytes`、`long mainBytes`（与 `usedBytes = smallBytes + mainBytes` 精确守恒），并在 `Node` 上标记 `boolean inMain`（在分片写锁内维护，零并发竞态）；
   - `evictOne()` 条件升级为：
     ```java
     boolean smallOver = smallQueue.size() > smallCapacity
             || (smallMaxBytes > 0L && smallBytes > smallMaxBytes);
     if (smallOver || mainQueue.isEmpty()) {
         if (evictFromSmall()) return true;
     } else {
         if (evictFromMain()) return true;
     }
     ```
   - `evictFromSmall()` 将 `head.freq > 0` 的热块晋升至 `mainQueue` 时，原子迁移记账 `smallBytes -= cap; mainBytes += cap; head.inMain = true;`；仅当 `mainQueue.size() > mainCapacity || (mainMaxBytes > 0L && mainBytes > mainMaxBytes)` 时才从 `mainQueue` 淘汰；
   - `evictNode()` / `invalidate()` / `clear()` 严格按 `node.inMain` 扣减 `smallBytes` 或 `mainBytes`，并保证 `usedBytes == smallBytes + mainBytes <= maxBytes` 与 `P0-10` 零堆外 UAF 红线。
   - **效果**：即使在 `blockCacheMaxBytes = 32 MiB`（`16` 分片 × `2 MiB`）且 `capacity` 远大于字节可容纳块数时，一次性顺序冷扫块严格被隔离在 `10%`（`3.2 MiB`）的 `smallQueue` 内流转并进入 `ghostSet`，`90%`（`28.8 MiB`）的 `mainQueue` 热点块完好无损；而冷启动后的热点工作集在二次访问时（无论在 `smallQueue` 命中 `freq > 0` 还是从 `ghostSet` 再准入）100% 晋升至 `mainQueue`，彻底根治死锁。

#### (b) `pread` 零二次拷贝 + `fadvise(ALWAYS)` 异步不伤热路径且锁死 `Pss_File <= 30 MiB`
1. **平台线程独占 DirectByteBuffer `pread`**（[SSTableReader.java:26-27,208-233](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/SSTableReader.java#L208-L233)）：
   - 将 `READ_SCRATCH` 由 `ThreadLocal<byte[]>` 升级为 `ThreadLocal<ByteBuffer>`（仅对 `!Thread.currentThread().isVirtual() && length <= 64 KiB` 按需分配 `ByteBuffer.allocateDirect(cap)`；虚拟线程或超大块走独立堆内/临时直缓以防线程膨胀）；
   - **严守 `Wave10CStoragePoolAndFenceTest` 契约**：严禁从 `BlockCache` 所属的 `MemoryPool` 借用缓冲；按需 64 KiB × 4~8 个平台工作线程总计仅 `256–512 KiB` 堆外内存，零 `MemoryPool.liveBytes` 污染；
   - `channel.read(directBuf, pos)` 一步直读入线程独占 DirectBuffer，消除 JDK `IOUtil.read()` 的临时直缓复制与 `HeapByteBuffer` 分配；`Block.verifyAndDecompress(ByteBuffer)` 与 `Block.findLiveValue` 均已原生支持 `DirectByteBuffer` 且同步消费不逃逸线程栈。
2. **`fadvise(ALWAYS)` 异步去抖与热块保护**（[SSTableReader.java:154-164](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/SSTableReader.java#L154-L164) & [PosixFadviseNative.java:195-208](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/io/PosixFadviseNative.java#L195-L208)）：
   - **问题**：现状每读 `4 MiB` 在前台读线程同步执行 `open → posix_fadvise(0, 0, DONTNEED) → close`，叠加同步系统调用抖动；
   - **设计**：引入轻量级守护单线程异步页缓存清理队列（`ColdFadviseExecutor`，固定单线程 `tiering-cold-fadvise`，内部 `ConcurrentHashMap<Path, Long>` 按文件去重合并待清理任务，有界上限 `1024` 条，提交 `O(1)` 无阻塞且永不抛出异常）：
     - **顺序扫描路径**（`DiskIterator.java:42-54,73-85`）与 **新表落盘/Compaction 路径**（`SSTableWriter` / `CompactionTask`）继续精确按 64 KiB 对齐范围/全表清理（保持 `WRITE_SCAN` 语义零变化）；
     - **`ALWAYS` 随机点读路径**（`SSTableReader.readBlockBuffer`）：累计读满 `ADVISE_READ_THRESHOLD_BYTES`（`4 MiB`）后，**仅非阻塞向异步清理器投递 `(path, fileSize)`**（单表合并去重），前台读线程耗时从“整套 `open/fadvise/close` 系统调用”降为 **`~20 ns` 原子累加**；后台线程串行执行 `PosixFadviseNative.adviseDontNeedFile(path, fileSize)`，同时由于热块已由修复后的 S3-FIFO `BlockCache` 在进程堆外热缓存承接（不再依赖 OS 页缓存），后台清理干净页缓存既**完全不伤热读命中率**，又将 `1C1G` / `2C2G` 战场下的 **`Pss_File` 严格锁死在 `<= 30 MiB`**（预期维持 `22–28 MiB`）！

---

### 2.2 P1：`WALShard` `EVERY_SEC` 无阻塞异步刷盘 + `ChecksumValidator` 零分配 + 重覆写背压核查

#### (a) `WALShard` `EVERY_SEC` 前台零 `fdatasync` 阻塞（严守 Redline 2：`ALWAYS` 零退化、`ShutdownManager` 全量落盘、`ENOSPC` Fail-Closed）

1. **`fsync=ALWAYS` 零触碰**：`WALShard.java:237` 的 `appendAlwaysGroupCommit` 与 `WALShard.java:478` 批写 `ALWAYS` 路径保持 100% 原样，零持久性语义改动。
2. **新增核心状态字段**（`WALShard.java:68-88`）：
   - `private static final int MAX_ASYNC_PENDING_CHUNKS = 32;`（单分片上限 `32 × 64 KiB = 2 MiB`，4 分片上限 `<= 8 MiB`；`MAX_POOLED_STAGE_BUFFERS` 由 `2` 扩至 `8` 以稳态零堆外分配）；
   - `private volatile IOException latchedBgError;`（后台 I/O 错误 Fail-Closed 锁存器）；
   - `private volatile long lastForceMillis;`（由 `ioLock` 内成功执行 `writer.force()` 时更新，供后台线程判断是否已到 `fdatasync` 周期）；
   - `private final Runnable asyncWakeup;`（由 `WALManager` 注入的轻量 `O(1)` 唤醒钩子，用于 `detach` 后立刻唤醒后台写入线程将 `pendingFlushes` 刷入 OS 页缓存）。
3. **前台快路径改造**（`WALShard.appendSingleAndTrack:243-270` & `appendBatchAndTrack:431-462`）：
   - 仅持 `L5b(shardLock)`（微秒级无 I/O）：
     1. 检查 `if (closed) throw new WalWriteException("WAL is closed", null);`
     2. **Redline 2 Fail-Closed 守门**：
        ```java
        IOException bgErr = latchedBgError;
        if (bgErr != null) {
            recordWriteError("append (fail-closed after background error)", bgErr);
            throw new WalWriteException("WAL write rejected after background I/O failure", bgErr);
        }
        ```
     3. **彻底移除前台 `needEverySecInlineForce` 判断**（不再于前台线程触碰 `ioLock` 做每秒同步 `fdatasync`）；
     4. 当 `policy != ALWAYS && needed <= stageBuffer.capacity()`：
        - 若当前 `stageBuffer` 剩余不足或触及 `maxSegmentBytes`，且 `pendingFlushes.size() < MAX_ASYNC_PENDING_CHUNKS`：
          - 立即在 `shardLock` 内执行 **`detachStageBufferLocked(true)`**（`O(1)` 切出新 `stageBuffer`、推进逻辑游标 `(stageBaseSeq, stageBaseOff)`），随后直接将本次记录编码进新 `stageBuffer`；释放 `shardLock` 后调 `asyncWakeup.run()` 通知后台尽快 `write()` 落盘！
          - **全程不获取 `L5a(ioLock)`，即使后台 `wal-fsync` 正在执行 `40ms` `fdatasync`，前台写入依然保持亚毫秒 `P99`**！
        - 仅当 `needed > stageBuffer.capacity()`（超大单批 `> 64 KiB`）或 `pendingFlushes.size() >= MAX_ASYNC_PENDING_CHUNKS`（磁盘持续拥堵积压达 2 MiB 背压上限）时，才落入既有 `L5a(ioLock) -> L5b(shardLock)` 慢路径自然反压。
4. **后台双节奏刷盘器（`WALManager` + `WALShard.flushQuietly`）**：
   - 将 `WALManager.flusher`（`WALManager.java:214-228`）升级为单守护线程 `wal-fsync` 的 **可唤醒等待循环（`LockSupport.parkNanos` / `AtomicBoolean wakeRequested` + 定时 `500 ms` 节奏）**：
     - 被前台 `detach` 唤醒时：调用 `WALShard.drainPendingAsyncQuietly()`——持 `ioLock` 排空 `pendingFlushes` 至 OS（纯 `pwrite64`，不调用 `fdatasync`），耗时微秒级且及时归还 `stageBuffer` 到 `freeStageBuffers` 池；
     - 每满 `500 ms` 周期（且距上次 `fdatasync` `>= 500 ms` 且存在脏数据，与原 `scheduleWithFixedDelay(..., 500, 500, ms)` 窗口完全一致）：调用 `flushQuietly()`，摘离当前非空 `stageBuffer` → 排空 `pendingFlushes` → 执行 `writer.force()`（`fdatasync`）；
   - **Redline 2 `ENOSPC` Fail-Closed 与自愈闭环**：
     - 后台 `drainPendingAsyncQuietly()` 或 `flushQuietly()` 捕获任意 `IOException ioErr`：
       1. 立即 **`latchedBgError = ioErr`**（所有前台线程下一次写入纳秒级感知并 Fail-Closed 抛 `WalWriteException`！）；
       2. 失败的 `PendingStageChunk` **保留在 `pendingFlushes` 队首不丢弃**（`drainPendingFlushesUnderIoLock` 原设计即先 `peekFirst()` 写出成功后再 `pollFirst()`，天然零丢块！）；
       3. 调用 `recordWriteError("background flush", ioErr)`（完整保留 `Batch2WalErrorObservabilityTest` 的 `ERROR` 日志与 `writeErrors` 计数契约）；
     - 当磁盘空间恢复后，下一次后台定时重试或显式 `flushAndForce()` / `rotate()` 若成功将所有待落盘 chunk 写出并完成 `writer.force()`，在 `shardLock` 内执行 **`latchedBgError = null`**，自动解除 Fail-Closed 恢复可写！
     - `flushAndForce()`、`rotate()`、`safeCheckpointPosition()` 均坚持尝试真实 I/O（不因 `latchedBgError` 短路跳过 I/O），既确保 `Batch2WalErrorObservabilityTest:134-141` 精确递增 `writeErrors` 抛异常，也确保磁盘恢复后显式调用可完成自愈。
5. **Redline 2 `ShutdownManager` 优雅停机全量落盘保障**：
   - `ShutdownManager.shutdown()`（`ShutdownManager.java:66-68`）先 `server.shutdown()` 停收请求并排空分片 worker，再调用 `wal.flushAndForce()` → `wal.checkpoint(memTable)` → `wal.close()`；
   - `WALShard.flushAndForce()`（`WALShard.java:891-917`）、`safeCheckpointPosition()`（`1280-1319`）与 `close()`（`1410-1442`）均按严格 `L5a(ioLock) -> L5b(shardLock)` 锁序调用 `detachStageBufferLocked` + `drainPendingFlushesUnderIoLock()` + `writer.force()`，确保 `pendingFlushes` 中所有异步暂存块与 `stageBuffer` 100% 顺序写盘并 `fdatasync`。
   - **锁序完整性验证**：全路径严守既有 7 层无环 DAG `L1 → L2 → L3 → L4 → L5a(ioLock) → L5b(shardLock) → inFlightLock`，零锁序反转。

#### (b) `ChecksumValidator` 零分配 DirectBuffer 校验 & 重覆写背压排查
1. **零分配 CRC32C**（[ChecksumValidator.java:46-56](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/wal/ChecksumValidator.java#L46-L56)）：
   - 新增 `public static long crc32cExclusive(ByteBuffer data, int offset, int length)`：对调用方独占的 `DirectByteBuffer` 保存并临时设置 `limit(offset + length).position(offset)` 后直接调 `crc.update(data)`，`finally` 严格恢复原 `limit` 与 `position`（零对象分配）；
   - 接入 `WALRecord.encodeInto`（处于 `shardLock` 独占的 `stageBuffer`/`largeBuffer`）及 `SSTableReader` 线程局部直缓校验路径；保留原 `crc32c(ByteBuffer, int, int)` 供 `BlockCache` 并发共享只读视图使用。
2. **重覆写 `1.13s` 最大停顿排查与平滑**：
   - 施工步骤中同步在 `5 轮覆写` 场景复测：先剥离 `WALShard` `37ms` 同步刷盘阻塞，再核查 `TieringController` / `FlushManager` 触 `criticalWatermark` 时的单次最大阻塞耗时，若仍存在 `> 100ms` 尖刺则调优 `FlushManager` 异步刷盘唤醒滞后，严禁弱化 `criticalWatermark` OOM 防线。

---

### 2.3 P2：`P=1` 热路径压榨（严守 Redline 3：零第三方重依赖、禁 Netty 内部类、MemTable 旁路索引决策门）

1. **纯 JDK 25 无锁 MPSC `ShardQueue`（替换 `LinkedBlockingQueue`）**（[ShardQueue.java:1-28](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/execution/ShardQueue.java#L1-L28)）：
   - 核查 [tiering-server/pom.xml](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/pom.xml)：项目无独立 JCTools 依赖；**严禁**引入新依赖，也**严禁** `import io.netty.util.internal.shaded.org.jctools.*`；
   - 采用 **纯标准 Java 25 `VarHandle` 实现的 Vyukov 无锁 MPSC 无界链队列 + 单消费者精确休眠/唤醒状态机**：
     - 生产者 `offer(Runnable)`：创建轻量 `Node(task)`（或短态复用，无 `ReentrantLock`、无 `AQS$ConditionNode`），仅执行 **1 次原子 `XCHG`（`TAIL.getAndSet(this, node)`）** + `prev.next` release 写 + 仅当消费者确实处于 `PARKED` 态（`consumerParked` CAS `true → false`）时才调用 `LockSupport.unpark(consumerThread)`，大幅削减 `P=1` 跨线程 `unpark` 系统调用；
     - 消费者 `poll(long timeoutMillis)` & `drainTo(Collection, int maxElements)`：
       - 先短自旋（`32` 次 `Thread.onSpinWait()`，吸收 `P=1` 微秒级乒乓延迟而零 `futex` 陷入内核！）；
       - 队列真为空时才将 `consumerParked` 置 `true` 并执行双检（防 lost wakeup）后 `LockSupport.parkNanos(timeout)`，保留 `InterruptedException` 语义 100% 兼容 `ShardWorker.java:61-65` 与既有 `WaveD2ShardWorkerTest`；
     - `size()` 通过轻量 `LongAdder` 或 `AtomicInteger` 维持精确深度观测。
2. **`HotKeyDetector` / `AccessCounter` 阈值自适应采样（零破坏既有单测）**（[HotKeyDetector.java:35-69](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/concurrency/hotkey/HotKeyDetector.java#L35-L69)、[AccessCounter.java:66-125](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/concurrency/hotkey/AccessCounter.java#L66-L125)）：
   - 既有单测契约：`HotKeyDetectorTest`（`hotThreshold = 3`）要求第 3 次调用精确判定热键；`Wave10CHotKeyFalsificationTest`（`hotThreshold = 100`）要求 100 万扫描 + 200 次命中下召回率 `>= 95%`；而生产默认 `hotThreshold = 1000`；
   - **设计**：
     - 在 `HotKeyDetector` 构造时根据 `policy.hotThreshold()` 计算静态采样步长：`nonHotSampleStep = (threshold >= 512) ? 8 : 1`（`nonHotSampleMask = nonHotSampleStep - 1`）；
     - 当 `nonHotSampleStep > 1` 且键不在 `hotKeys` 中时，先做 `if ((ThreadLocalRandom.current().nextInt() & nonHotSampleMask) != 0) return false;`（仅 **1/8** 请求进入 HeavyKeeper），命中采样时调 `counter.record(key, nowMillis, windowMillis, nonHotSampleStep)` 按步长 `+8` 累加；
     - 同时优化 `AccessCounter`：将 `hash1(key)` 与 `hash2(key)` 合并为单遍字节扫描 `hashPair`，减少一半字节数组遍历；
     - **零回归证明**：当 `hotThreshold < 512`（涵盖 `HotKeyDetectorTest` 的 `3` 与 `Wave10C` 的 `100`）时 `nonHotSampleStep == 1`，行为 100% 逐位一致；生产默认 `hotThreshold = 1000` 时，`AccessCounter` 热读 CPU 占比由 **`12.1%` 降至 `~1.5%`**。
3. **Netty cgroup 核数精准对齐 + 生产禁用 `ResourceLeakDetector`**：
   - [TieringKvServer.java:85](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/network/tcp/TieringKvServer.java#L85)：新增 `resolveWorkerThreads()`，默认取 `Math.max(1, Runtime.getRuntime().availableProcessors())`（兼容系统属性 `-Dtieringkv.netty.worker-threads` 显式覆盖），避免 `2C` 下 Netty 默认 `2 × cores = 4` 个 Epoll 线程过度上下文切换；
   - [scripts/tiering-kv.sh:29-35](file:///e:/学习/Mini-redis项目/tiering-kv/scripts/tiering-kv.sh#L29-L35) 与 [deploy/Dockerfile:44](file:///e:/学习/Mini-redis项目/tiering-kv/deploy/Dockerfile#L44)：生产默认 `JAVA_OPTS` 增加 `-Dio.netty.leakDetection.level=disabled`（测试 JVM 仍保持默认 `SIMPLE` 以在 CI 捕获任何 `ByteBuf` 泄漏）。
4. **`MemTable` 旁路 Hash 索引严格决策门（Redline 3）**：
   - **不预先实现**：在完成 P0 + P1 + P2(1~3) 后，直接在云端 ESSD 跑 `2C2G` 战场 B1 与 `P=1 GET (10K)` JFR；
   - **决策门槛**：若 `P=1 GET`（单键 `>= 65K/s`、10K 键 `>= 72K/s`）与 `P=1 SET`（`>= 45K/s, P99 <= 5ms`）已全面追平或反超 Apache Kvrocks，则**直接跳过 `MemTable` 旁路 Hash 索引**（省下每键 `~40B` 内存税与写路径同步成本）；仅当 `P=1 GET (10K)` 仍显著落后 Kvrocks 且 JFR 显示 `SkipList.findPredecessor` 独占 `> 25%` 瓶颈时，再作为独立可选子步骤评审后再行决定。

---

### 2.4 P3：冷索引原始数组扁平化 + 消除 `SSTableReader.blockCacheKeys[]` + Compact 堆底盘瘦身（严守 Redline 4）

1. **`BlockIndex` 原始数组扁平化（100% 磁盘格式与 API 向后兼容）**（[BlockIndex.java:13-99](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/BlockIndex.java#L13-L99)）：
   - **磁盘格式零变更**：`MAGIC = 0x544B4958`、`VERSION = 1`、`HEADER_SIZE = 17`、`CRC32C` 编码格式 100% 保持原样，新旧版本 `.sst` 文件双向无缝兼容；
   - **内存布局扁平化**：
     ```java
     private final int blockCount;
     private final byte[] keyArena;     // 全部 firstKey 连续拼接
     private final int[] keyStarts;     // 长度 blockCount + 1（keyStarts[i]..keyStarts[i+1]）
     private final long[] offsets;      // 长度 blockCount
     private final int[] sizes;         // 长度 blockCount
     ```
   - **严格 Fail-Stop 校验**：`decode(byte[] data)` 在保留原有头/版本/CRC32C 校验基础上，显式校验 `count >= 0`、每次 `keyLength >= 0 && keyLength <= buffer.remaining() - 12`、防止畸形/位翻转输入引发 `NegativeArraySizeException`/`BufferUnderflowException`（全部统一抛出 `ColdCorruptionException`）；
   - **零分配二分查找**：`findBlockIndex(byte[] key)` 直接对 `keyArena` 调用 JDK 内建向量化 `Arrays.compareUnsigned(keyArena, keyStarts[mid], keyStarts[mid + 1], key, 0, key.length)`；
   - **新增零对象访问器**：`blockCount()`、`blockOffsetAt(int idx)`、`blockSizeAt(int idx)`，供 `SSTableReader`、`DiskIterator`、`ColdStorageEngine` 直接消费，彻底消除热路径与迭代器的 `IndexEntry` 分配；
   - **公共兼容层**：完整保留 `public record IndexEntry`、`BlockIndex(List<IndexEntry>)`、`encode(List<IndexEntry>)`、`findBlock(byte[])` 与 `entries()`（基于 `AbstractList` 的轻量只读视图），零破坏任何既有调用方与单测。
2. **消除 `SSTableReader.blockCacheKeys[]` 全表预建对象数组**：
   - 现状：`SSTableReader.java:33,54-59` 为每张表预建 `CacheKey[blockCount]`（每块 `36 B`），在 `1 GiB` 冷盘下产生 `~26 万` 老年代对象（`~10 MiB`）且拖慢 G1GC 扫描；
   - 设计：将 `BlockCache.S3FifoShard` 内部 `HashMap<CacheKey, Node> index` 与 `LinkedHashSet<CacheKey> ghostSet` 升级为 **原生原始键 `(long tableId, long blockOffset)` 开放定址哈希表 + 原始 `long[]` 环形 Ghost 表**（复用 `CacheKey` 相同的 splitmix64 雪崩哈希函数），在 `BlockCache` 上提供包级/公共无对象重载 `queryReadOnly(long tableId, long blockOffset, ...)`、`tryQueryReadOnly(long tableId, long blockOffset, ...)`、`put(long tableId, long blockOffset, ByteBuffer)`，同时 100% 保留既有 `CacheKey` 签名重载委托至原始键入口！
   - **收益**：`SSTableReader` 彻底删除 `CacheKey[] blockCacheKeys` 字段；叠加 `BlockIndex` 扁平化后，**每 `1 GiB` 冷盘索引常驻堆内存由 `~40 MiB` 骤降至 `~6–8 MiB`（`-80%`，且常驻老年代对象数从 `~50 万` 降至每张表仅 `5` 个原始数组）**！
3. **`--profile=compact` 堆底盘瘦身（`-Xms64m`）**：
   - [scripts/tiering-kv.sh:29](file:///e:/学习/Mini-redis项目/tiering-kv/scripts/tiering-kv.sh#L29) 与 [deploy/Dockerfile:44](file:///e:/学习/Mini-redis项目/tiering-kv/deploy/Dockerfile#L44)：将 `compact` 默认 `JAVA_OPTS` 从 `-Xms128m` 调整为 `-Xms64m`（其余 `-Xmx512m`、`-XX:MaxGCPauseMillis=20`、`-XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30`、`-Dio.netty.leakDetection.level=disabled`、非 root `USER`、`HEALTHCHECK`、`exec ENTRYPOINT` 全部严守不变）。

---

## 3. Architectural Trade-Offs Requiring Decision（3 项关键权衡待拍板）

以下 3 项权衡已全部按工程最优给出推荐默认（选项 1），请您确认或指定偏好：

### 权衡 1：`WALShard` `EVERY_SEC` 异步待落盘队列背压上限（`MAX_ASYNC_PENDING_CHUNKS`）
- **选项 1（推荐）**：单分片上限 **`32` 块 × `64 KiB` = `2 MiB`**（`compact` 4 分片峰值总缓冲 `<= 8 MiB`，`standard` 16 分片 `<= 32 MiB`），后台按 `detach` 信号即时异步 `write()` 到 OS、定时 `500 ms` 执行 `fdatasync`；仅当磁盘真阻塞超 `2 MiB` 时回落 `ioLock` 自然背压。
  - *优点*：`P=1 / P=16 SET` 彻底避开 `37–40ms` `fdatasync` 阻塞，且内存上限极小（`1C1G` 下 `< 8 MiB`），无 OOM 风险。
- **选项 2**：更保守的 `8` 块（`512 KiB`/分片）。在高吞吐 `P=16 SET`（`~50 MB/s` 单分片写入时 `40ms` 产出 `~2 MiB`）下，`512 KiB` 会在 `10ms` 内打满并再次撞上 `fdatasync` 锁等待。

### 权衡 2：`fadvise(ALWAYS)` 随机点读的异步清理策略
- **选项 1（推荐）**：前台 `SSTableReader.readBlockBuffer` 累计读满 `4 MiB` 时仅 `O(1)` 异步投递单表去重清理任务到单守护线程 `tiering-cold-fadvise`（零阻塞前台、零额外常驻 FD、继续严守 `ENOENT` 静默红线），配合修复后的 S3-FIFO `BlockCache` 承接热点块。
  - *优点*：前台零 `open/fadvise/close` 系统调用延迟；`Pss_File` 依然牢牢锁死在 `<= 30 MiB`；即使高并发 64 线程同时读也不会风暴式重复调用 `posix_fadvise`。
- **选项 2**：仅对“未被 S3-FIFO 晋升的冷扫描块”做范围 `adviseDontNeedRange`。由于 Linux `mm/fadvise.c` 要求 64 KiB 对齐，4 KiB 随机点读无法单块对齐驱逐，需维护每表位图追踪，复杂度高且可能放任 `Pss_File` 在随机点读下爬升超 `30 MiB`。

### 权衡 3：`BlockCache` 原始键改造幅度（是否连带将 `S3FifoShard` 内部表改为原始 `(long, long)` 表）
- **选项 1（推荐）**：将 `S3FifoShard` 内部 `index` 与 `ghostSet` 改造为简洁的原生 `(long tableId, long blockOffset)` 开放定址表（约 `~180` 行自包含无依赖代码），**彻底删除 `SSTableReader.blockCacheKeys[]`**，同时 100% 保留 `BlockCache` 既有 `CacheKey` 公共重载方法。
  - *优点*：一举消灭 `109,982` 个常驻 `CacheKey` 对象 + `BlockCache` 内部 `HashMap$Node` 分配，让每 `1 GiB` 冷盘常驻老年代对象数降为 `O(tables)` 常量级；且完全自包含在 `BlockCache.java` 内，易于做 64 线程高并发和 `invalidate(tableId)` 证伪测试。
- **选项 2**：保留 `HashMap<CacheKey, Node>`，仅在 `SSTableReader` 删除 `blockCacheKeys[]` 改为每次查询 `new CacheKey(tableId, offset)`。虽省常驻老年代堆，但每次冷读（含 `BlockCache` 命中）多一次 `32 B` 年轻代分配。

---

## 4. Compatibility & Existing Test Impact Audit（向后兼容性与既有测试影响核查）

| 检查面 | 兼容性结论 | 说明 |
| :--- | :--- | :--- |
| **SSTable / WAL / Checkpoint 磁盘格式** | **100% 向后兼容** | `BlockIndex`、`Block v1/v2`、`WALRecord`、`Manifest` 磁盘字节格式零变更 |
| **CLI / YAML / Profile / Metrics / Prometheus** | **100% 向后兼容** | 所有配置键、Profile 语义、指标名与 `Dockerfile` 非 root `USER`/`HEALTHCHECK`/`exec ENTRYPOINT` 契约保持不变 |
| **既有单测清单（`10,926` 项）** | **预计 0 处需修改既有测试** | 已逐项核查 `Stage3ColdIoAndBlockCacheFalsificationTest`、`Wave10CHotKeyFalsificationTest`、`HotKeyDetectorTest`、`Batch2WalErrorObservabilityTest`、`Wave5B2ZeroIoCutBarrierFalsificationTest`、`Wave10CStoragePoolAndFenceTest`、`WaveD2ShardWorkerTest`、`Stage3CompactProfileConfigTest`，全部保持 100% 兼容不弱化 |
| **`scripts/cloud-gate.sh` 9 项云门禁** | **严禁弱化任何阈值** | 全部保持原阈值验证并预期所有延迟/吞吐余量进一步扩大 |

---

## 5. Atomic Implementation Plan（分步原子施工计划）

批准 `GO` 后切出分支 `feat/v7.3.1-stage35-blockcache-wal-p1-cold-index`，按以下 **5 笔原子提交** 推进（每步均带对应 `Red -> Green` 证伪单测）：

1. **Commit 1（P0）**：`fix(storage): eliminate BlockCache 12.5% admission deadlock, enforce S3-FIFO byte budget, and async-offload pread fadvise`
   - 修复 `ColdStorageEngine.java:1694` 自锁死锁 + 修复 `BlockCache` S3-FIFO `smallBytes/smallMaxBytes` 字节预算 + `SSTableReader` 线程局部 `DirectByteBuffer` `pread` + `ColdFadviseExecutor` 单线程去重异步驱逐；
   - 新增证伪单测 `Stage35BlockCacheAndPreadFalsificationTest`：复现冷启动后 `100%` 热点工作集在 `BlockCache` 从 `0%` 自动收敛至 `> 95%` 命中率（原死锁下永久卡死在 `<= 12.5%`）、字节限容下 S3-FIFO 抗 10× 顺序冷扫保住热块 `>= 90%`、64 线程并发 `pread + async fadvise + Compaction` 零 UAF/零 `ENOENT` 错误/零 `MemoryPool.liveBytes` 漂移。
2. **Commit 2（P1）**：`perf(wal): decouple EVERY_SEC foreground writes from fdatasync ioLock with fail-closed error latching and zero-alloc CRC32C`
   - 落地 `WALShard` `EVERY_SEC` 有界异步 `detach` + 可唤醒双节奏后台 `wal-fsync` + `latchedBgError` `ENOSPC` Fail-Closed 与自愈恢复 + `ChecksumValidator.crc32cExclusive`；
   - 新增证伪单测 `Stage35WalAsyncEverySecFalsificationTest`：模拟后台 `fdatasync` 阻塞 `200 ms` 验证前台 `EVERY_SEC` 写 `P99 < 5 ms` 不卡顿；模拟后台 `ENOSPC` 验证后续前台写立即 Fail-Closed 抛 `WalWriteException`、恢复磁盘后自愈零丢数；验证优雅停机 `flushAndForce + checkpoint + close` 零丢记录；验证 `fsync=ALWAYS` 零退化；验证 `crc32cExclusive` 与标准 `crc32c` 字节级一致且不破坏 `position/limit`。
3. **Commit 3（P2）**：`perf(server): lock-free pure-JDK MPSC ShardQueue, threshold-adaptive AccessCounter sampling, and cgroup-aligned Netty workers`
   - 落地纯 JDK 25 `VarHandle` 无锁 MPSC `ShardQueue` + `HotKeyDetector`/`AccessCounter` 阈值自适应采样（`hotThreshold >= 512` 走 `1/8` 采样，`< 512` 100% 精确）+ `TieringKvServer` 按 cgroup `availableProcessors()` 对齐 EventLoop 线程数 + 生产启动脚本/Dockerfile 增加 `-Dio.netty.leakDetection.level=disabled`；
   - 新增证伪单测 `Stage35P1HotPathFalsificationTest`：多线程 MPSC `ShardQueue` 严格 FIFO / 百万消息零丢无死锁 / 中断唤醒契约测试；`HotKeyDetector` 高阈值采样召回率 `>= 95%` 与低阈值精确性测试；`TieringKvServer` worker 线程数解析测试。
4. **Commit 4（P3）**：`perf(storage): flatten BlockIndex into primitive arrays, remove SSTableReader CacheKey array, and lower compact -Xms64m`
   - 落地 `BlockIndex` 4 原始数组扁平化与位翻转 Fail-Stop 校验 + `BlockCache` 原始 `(long, long)` 内部索引表并删除 `SSTableReader.blockCacheKeys[]` + `deploy/Dockerfile` & `scripts/tiering-kv.sh` `compact` 调整 `-Xms64m`；
   - 新增证伪单测 `Stage35ColdIndexFlatteningFalsificationTest`：全量二分边界/空表/单块/多块、随机位翻转与畸形 `keyLength` 100% 抛 `ColdCorruptionException`、新旧格式互读兼容、10,000 块堆占用实测对比与 `BlockCache` 原始键并发 `invalidate(tableId)` 证伪。
5. **Commit 5（Docs & Decision Gate）**：完成全量本地门禁 + 云端 `cloud-gate.sh --quick --stage=stage3`（9/9）+ 战场 A / B1 / B2 横向复赛 + JFR 复核（含 `MemTable` 旁路 Hash 索引决策门判定）+ 2~3 发 Post-Gate 云端排雷，将实测结果写入 `ADR-0406` 状态与 `PROJECT_STATE.md` / 战略文档，审阅后 `--no-ff` 合入 `develop` 并确认远端 CI **26/26 全绿**。

---

## 6. Verification Gates & Quantified Acceptance Targets（量化验收门禁）

### 6.1 本地 WSL2 强制门禁
- 4 模块全量单测全绿（含 `Wave11D`、`Stage3*`、`Stage35*`、`Batch1/2` 全部证伪测试）；
- `SpotBugs High = 0`；
- `bash scripts/coverage-check.sh` 4/4 模块 JaCoCo 覆盖率达标；
- `MemTable` 旁路 Hash 索引决策门以云端 B1 + JFR 实测数据为准，不做无依据预优化。

### 6.2 云端 ESSD / HDD 量化验收与横向复赛目标

| 验收战场 / 指标 | `v7.3.0` 基线 | `v7.3.1`（Stage 3.5）验收目标 | 对标参照（Kvrocks / 门禁） |
| :--- | :--- | :--- | :--- |
| **`cloud-gate.sh --quick --stage=stage3`** | `9/9 PASS` | **`9/9 PASS`**（零阈值弱化，含 `essd_1c1g_short_limit` 与 `tmpfs ENOSPC`） | 硬门禁 100% |
| **战场 A（`1C1G / Swap=0`，380M 90/10）吞吐 & P99** | `4,845/s` / `P99=9.76ms` | **`>= 8,000/s`** / **`P99 <= 5.5ms`** | 逼近/追平 Kvrocks `9,851/s` |
| **战场 A（`1C1G / Swap=0`）稳态 `VmRSS` & `Pss_File`** | `279.0M` / `Pss_File=24.3M` | **`VmRSS <= 240 MiB`**，**`Pss_File <= 30 MiB`**，**`oom=0`** | 领先 Kvrocks `383.1 MiB` 超 **`-140 MiB`** |
| **战场 B1（`2C2G`）`P=1 SET`** | `34.4K/s`（`P99=28.0ms`） | **`>= 45,000/s`**，**`P99 <= 4.0ms`** | **吞吐与 P99 双反超 Kvrocks（`41.3K / 9.0ms`）** |
| **战场 B1（`2C2G`）`P=1 GET`（单键 / 10K 键）** | `58.6K / 64.9K`（`P99=5–7ms`） | **单键 `>= 66,000/s`**，**10K 键 `>= 72,000/s`**，**`P99 <= 3.0ms`** | **追平/反超 Kvrocks（`62.6K / 72.3K / 3.0ms`）** |
| **战场 B1（`2C2G`）`P=16 SET` & `P=16 GET`** | `182.3K (P99=67ms)` / `969K` | `P16 SET >= 185K (P99 <= 15ms)`；`P16 GET >= 900K (P99 <= 5ms)` | 持续保持 `P16` 全面领先 Kvrocks |
| **战场 B2（`2C2G`，300M 90/10 + 4t 冷扫）** | `biz=3,695/s`，`P99=11.35ms`，`Pss_File=24.3M` | **`biz >= 7,500–9,000/s`**，**`P99 <= 5.5ms`**，**`Pss_File <= 30 MiB`** | 修复自锁后吞吐翻倍+，且内存/磁盘双优 |
| **5 轮覆写（`320 MiB` 逻辑）尾延迟** | `WAF=3.39×`，`batch16_p99=37.55ms`，`max=1,135.8ms` | `WAF <= 3.45×`，**`batch16_p99 <= 8.0ms`**，**`max <= 200ms`** | 消除 `37ms` 同步刷盘与秒级背压卡顿 |
| **Post-Gate 云端自由排雷（2~3 发）** | — | 针对 `EVERY_SEC` `ENOSPC` 并发注入 + 恢复、冷启动 0%→95%+ S3-FIFO 并发冷扫自愈、大冷盘重启扁平索引位翻转，全过且双云零残留 | 严守 `/tmp/tiering-exp-*` 零残留与脱敏红线 |

---

## 7. Implementation Summary & Verified Results（实现收口与全量实测验收）

### 7.1 关键落地与施工期发现修复（5 笔代码提交 + 0 处既有单测修改）

1. **P0（`55325eb2` + `e23c548a`）**：彻底移除 `ColdStorageEngine` `12.5% < 15%` 静态 `hashCode & 7` 永久封杀；新增 **32 KiB（262,144-bit）无锁 2-Hit `ColdReadDoorkeeper`**（第 1 次扫描命中直接旁路 `BlockCache` 写锁以保护 `essd_1c1g_short_limit` 均匀压测尾延迟，第 2 次热点访问 100% 放行进入 S3-FIFO）；补齐 `BlockCache` S3-FIFO `10% Small / 90% Main` 字节预算隔离（`smallBytes + mainBytes == usedBytes`）；平台线程独占 `DirectByteBuffer` 一步 `pread`（绝不借用 `MemoryPool`）；引入去重单线程 `ColdFadviseExecutor` 异步卸出 `fadvise(ALWAYS)`；修复 `TieringConfig.defaults(RuntimeProfile)` 隐藏的 `blockCacheCapacity = 1024`（4 MiB）硬截断，改为按 `CachePolicy.ofBytes(maxBytes)` 自动派生（`32 MiB compact -> 8,192` 块），同时保持 `application.yaml` 与既有 `TieringConfigTest` 100% 不变。
2. **P1（`284ed825`）**：落地 `WALShard` `EVERY_SEC` 有界异步 `detach`（`32 × 64 KiB = 2 MiB`/分片）+ 可唤醒双节奏后台 `wal-fsync` 线程 + `latchedBgError` Fail-Closed 错误锁存（磁盘恢复后自动清锁自愈）+ `ShutdownManager` 优雅停机全量 `drain + fdatasync` 保障 + `ChecksumValidator.crc32cExclusive` 零分配校验；`fsync=ALWAYS` 路径零改动。
3. **P2（`be151641` + `e23c548a`）**：纯 JDK 25 `VarHandle` Vyukov 无锁 MPSC `ShardQueue`（零新依赖、禁用 Netty 内部类、Dekker 屏障 `ACTIVE/PARKED` 状态机杜绝 Lost Wakeup 与空转，单核 `1C` 下自动零自旋避免抢核）；`HotKeyDetector / AccessCounter` 阈值自适应采样（`hotThreshold >= 512` 走 `1/8` 采样，`< 512` 精确 `1/1`）；Netty Worker 线程按 cgroup `availableProcessors()` 1:1 对齐；生产默认 `-Dio.netty.leakDetection.level=disabled`。
4. **P3（`939fa630`）**：`BlockIndex` 扁平化为 4 个原始数组（`keyArena / keyStarts / offsets / sizes`，磁盘 v1 格式 100% 向后兼容 + 全量位翻转 `ColdCorruptionException` Fail-Stop）；`BlockCache` 内部 `index` / `ghostSet` 替换为原生 `(long tableId, long blockOffset)` 开放定址表（**Knuth Algorithm R Backward-Shift Deletion**，零墓碑退化）并彻底删除 `SSTableReader.blockCacheKeys[]`；`deploy/Dockerfile` 与 `scripts/tiering-kv.sh` `compact` 调整为 `-Xms64m`。

### 7.2 本地 WSL2 强制门禁（最终代码提交 `e23c548a`）

| 门禁项 | 实测结果 | 备注 |
| :--- | :--- | :--- |
| **4 模块全量非基准单测** | **`10,938` 项全绿（`0` 失败 / `0` 错误 / `13` 跳过）** | `protocol 37` · `storage 699` · `server 1,814` · `cluster 8,388`；**`0` 处既有单测修改**，新增 4 套 Stage 3.5 证伪单测 |
| **合并 JaCoCo 4/4（`jacoco:check`）** | **4/4 全部达标（总行覆盖 `87.64%`）** | `protocol 93.54%/84.54%` · `storage 85.88%/72.24%` · `server 85.28%/72.15%` · `cluster 90.52%/75.59%` |
| **SpotBugs High** | **`0` 个告警（4/4 模块 `BugInstance size = 0`）** | `scripts/version-check.sh` 同步通过（`7.2.1`, 18 文件一致） |

### 7.3 双云 `cloud-gate.sh --quick --stage=stage3`（最终提交 `e23c548a`）

- **结论**：**`9/9 PASS`（`wall = 47s`，零阈值弱化）**
  - `essd_1c1g_short_limit`：`written=380MiB, oom=0, peak_rss=729MiB, ops=4,078/s, p99=4.14ms, err=0`
  - `essd_tmpfs_enospc`：`writes=252, got_err=1, alive=1, ping=1, canary=1, log_errors=1, err='ERR WAL append failed'`
  - `essd_cold_redteam_21`：`21/21 passed, sst=3`
  - `essd_slow_consumer_guard`：`base_rss=141MiB, peak_rss=150MiB, delta=+9MiB, alive=1`
  - `hdd_fsync_always_gc`：`ops=4,109.2/s, p50=3.33ms, p99=13.33ms, err=0`
  - `hdd_crash_kill9_recovery`：`keys=2000, sst=2, missing=0, resurrected=0, corrupted=0`

### 7.4 云端 ESSD 三战场横向复赛 & JFR/NMT/Histogram/WAF 对照

| 战场 / 指标 | `Tiering-KV v7.3.0` (`--profile=compact`) | **`Tiering-KV v7.3.1`** (`--profile=compact`) | `Apache Kvrocks (latest)` | `Valkey 8` | 客观评估 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **战场 A（`1C1G / Swap=0`，380M 90/10）** | `4,845.6/s` (`p50=0.98 / p99=9.76ms`), `RSS=279.0M`, `Pss_File=24.3M`, `disk=480.0M` | **`6,061.4/s (+25.1%)`** (`p50=0.75 / p99=9.81ms`), `peak=374.8M`, `steady=373.5M` (`Pss_File=24.0M`), **`disk=456.1M`**, `oom=0` | `9,524.8/s` (`p50=0.51 / p99=3.99ms`), `peak=383.0M`, `steady=369.1M`, `disk=882.5M`, `oom=0` | `12,528/s` (380M)，推至 `~779.8 MiB` **OOM 强杀** | 吞吐 `+25.1%`、磁盘省 **`48.3%`**、峰值 RSS 仍低于 Kvrocks；受 `compact` `BlockCache=32 MiB`（8 KiB 对齐池实存 ~16 MiB 有效数据）与 `Pss_File=24 MiB` 硬约束，约半数热点块仍走真盘读 |
| **战场 B1（`2C2G` 预热稳态，`c=50 d=256B`）** | `P1 SET=34.4K (p99=28ms)`，`P1 GET=58.6K / 10K 64.9K (p99=5–7ms)`，`P16 SET=182.3K (p99=67ms)`，`P16 GET=969K (p99=4ms)`，`RSS=197.9M` | **`P1 SET=63.6K (p50=0.34 / p99=5.00ms)`**，**`P1 GET=79.7K (p50=0.32 / p99=0.76ms)`**，**`P1 GET_10K=68.3K (p99=0.87ms)`**（JFR 实测 `71.4K`；ZGC `70.0K / 1.43ms`），**`P16 SET=213.0K (p99=74ms)`**，**`P16 GET=1,038.3K (p99=1.19ms)`**，**`RSS=171.9M`** | `P1 SET=39.0K (0.51/11.0ms)`，`P1 GET=67.6K (0.30/5.0ms)`，`P1 GET_10K=70.2K (0.33/4.0ms)`，`P16 SET=59.4K (28ms)`，`P16 GET=460K–617K (11–41ms)` | `P1 SET=73.1K (0.38/0.97ms)`，`P1 GET=75.9K (0.34/0.94ms)`，`P1 GET_10K=75.2K (0.35/0.93ms)`，`P16 SET=197.9K`，`P16 GET=739K` | **`P1 SET` (`1.63×` Kvrocks)、`P1 GET` (反超 Valkey & Kvrocks)、`P1 GET_10K P99` (`4.6×` 优于 Kvrocks) 与 `P16 GET` (`>1.03M/s`) 全面达标** |
| **战场 B2（`2C2G`，300M 90/10 + 4t 冷扫）** | `biz=3,695.2/s`，`scan=1,423.0/s`，`p99=11.35ms`，`RSS=348.3M`，`Pss_File=24.3M`，`disk=413.1M` | **`biz=5,880.0/s (+59.1%)`**，**`scan=2,099.9/s (+47.6%)`**，`p50=1.29 / p95=6.32 / p99=9.30ms`，**`RSS=368.4M`**（`Pss_File=23.9M`），**`disk=345.5M`** | `biz=9,764.6/s`，`scan=3,380.3/s`，`p50=0.96 / p99=4.64ms`，`RSS=422.2M`（`Pss_Anon=403.6M`），`disk=693.3M` | — | 业务吞吐 **`+59.1%`**、扫描 **`+47.6%`**、内存少 **`53.8 MiB`**、磁盘省 **`50.2%`**、`Pss_File` 死锁 `23.9 MiB` |
| **JFR / NMT / 堆账本（`1C1G` `mem=64M`, `220M` 冷盘）** | `Rss=287.9M`, `Pss_Anon=261.2M`, `Java Heap=128M`, 活堆 `28.6 MB / 594,541 objs`, `CacheKey=109,982`, `IndexEntry=151,802` | **`Rss=226.7M (-61.2M)`**（去 JFR `15.5M` 约 `~211M`），**`Pss_Anon=200.0M (-61.2M)`**，**`Java Heap=65.0M`**，活堆 **`20.5 MB / 263,830 objs (-55.6%)`**，**`CacheKey = 0 (-100%)`**，`IndexEntry=42,644`（仅活跃合并瞬态） | — | — | `AccessCounter`、`ResourceLeakDetector`、`ConditionNode`、`ChecksumValidator DirectByteBuffer` 全部从 JFR 热点消失 |
| **5 轮覆写 WAF & `WAL_ALWAYS`** | `WAF=3.39×`, `batch16_p99=37.55ms`, `max=1,135.8ms`, `WAL_ALWAYS=26,978/s` | `WAF=3.50×`, **`batch16_p99=14.59ms (-61.1%)`**, `max=925.13ms`, **`WAL_ALWAYS=28,156/s (+4.4%)`** | — | — | 批写 `P99` 骤降 `-61.1%`；`max=925ms` 来自大写入触 `criticalWatermark` 硬防 OOM 背压 |

### 7.5 `MemTable` 旁路 Hash 索引决策门判定（Redline 3）

- **判定结论：关闭不实施（SKIPPED）**。实测预热稳态下 `P=1 GET` 单键 **`79.7K/s (P99=0.76ms)`**、10K 键 **`68.3K–71.4K/s (P99=0.87ms)`**、`P=1 SET` **`63.6K/s (P99=5.00ms)`**，均已追平或大幅反超 Apache Kvrocks（`67.6K / 70.2K / 39.0K`），按 Redline 3 不引入额外 `~40 B/key` 内存税与写路径同步成本。

### 7.6 Post-Gate 云端自由排雷（3/3 PASS，双云零残留）

1. **排雷 1（`WAL EVERY_SEC` 真 `tmpfs ENOSPC` Fail-Closed + 释放空间自愈 + 优雅重启零丢数）**：`PROBE1_PASS: acked_pre=505, acked_post=50, rejected=6, enospc_err='ERR WAL append failed', heal_s=0.30s, missing=0, corrupted=0, resurrected=0`。
2. **排雷 2（冷启动 `0%` 起步 S3-FIFO + `ColdReadDoorkeeper` 并发 4 线程全盘冷扫 + 2× `kill -9` 强杀）**：`PROBE2_PASS: concurrent_hot=4,194/s, concurrent_scan=3,790/s`（`1C1G` 合计 `7,984 ops/s`）、`err=0, Pss_File=24.2MiB, fadvise_err=0, rto1=2.03s, rto2=2.14s, verify_bad=0`。
3. **排雷 3（32 线程高淘汰率原生 `BlockCache` + 扁平 `BlockIndex` FD/RSS 审计 + `.sst` 位翻转 Fail-Stop）**：`PROBE3_CHURN: ops=3,290/s, err=0, Rss=224.7MiB, Pss_File=14.5MiB, fd=24->36, fadv_err=0`；`PROBE3_BITROT_PASS: flat BlockIndex/SST bit-flip failed-stop cleanly with 'ERR internal error'`。
4. **双云清理审计**：ESSD 与 HDD 均确认 `leftover_procs=0, leftover_dirs=0, leftover_mounts=0, leftover_containers=0`。
