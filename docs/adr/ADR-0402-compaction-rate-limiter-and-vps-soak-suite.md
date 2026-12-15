# ADR-0402: Wave 11D — 后台 Compaction 令牌桶限速与 4 GB HDD VPS 长稳态浸泡测试套件

- **状态**：Accepted（Tech Lead 拍板 `1 / 1 / 1` + 2 条实现红线，已完成 WSL2 3 轮交替 A/B、JFR 与含 `kill -9` 崩溃浸泡冒烟验收，详见 [v7.2.0-wave11d-report.md](../benchmark/v7.2.0-wave11d-report.md)）
- **日期**：2026-12-15
- **版本目标**：`v7.2.0` Wave 11D（`v7.2.0` 发版前最后收官小波 — 工业化慢盘保护与长稳态抗揍验证）
- **基线提交**：`develop @ 84ed14f4be5ef3ab905211d5c509bc59fc56a532`（Wave 11A + 11B + 11C 已合入且远端 Linux CI 26/26 全绿）
- **关联决策**：
  - [ADR-0018](ADR-0018-sstable-format.md) / [ADR-0019](ADR-0019-compaction-strategy.md) / [ADR-0020](ADR-0020-tiering-controller.md)（SSTable 写入、Compaction 与分层调度）
  - [ADR-0323](ADR-0323-leveled-compaction.md)（Leveled Compaction 元数据与合并执行）
  - [ADR-0350](ADR-0350-durability-and-enospc-fail-closed.md)（持久性与 `ENOSPC` Fail-Closed 红线）
  - [ADR-0376](ADR-0376-consistent-physical-snapshot.md)（7 层无环锁序 `L1..L4` 与 `ColdSnapshotPin` 延迟回收）
  - [ADR-0396](ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md) / [ADR-0397](ADR-0397-blocked-bloom-footer-v2-block-v2-lz4-and-blockcache-rwlock.md) / [ADR-0401](ADR-0401-resp2-fast-command-pipeline-and-cold-read-zero-copy.md)（4K 堆外池、SSTable v2 LZ4、16 分条悲观 `StampedLock` 与 `P0-10` 零堆外 UAF）

---

## 1. Context & Verified Baseline（上下文与只读代码实勘）

### 1.1 背景与工业化短板

Wave 11A–11C 已将单机与集群性能推上新高（单机热读 **`6.35M ops/s`**、单机冷读 **`3.44M ops/s`**、跨 Region 2PC 写 **`4.51K ops/s`**、单 Region 集群写 **`25.3K ops/s`**，远端 CI 26/26 全绿）。在 `v7.2.0` 正式发版并部署到真实低配慢盘环境（如 **4 GB RAM / Xeon E5 / HDD VPS** 跑 24–72 小时浸泡）前，存在两项高价值、低侵入的工业化收官项：

1. **慢盘/HDD 下后台 Compaction 无写入限速，且当前持锁执行完整磁盘合并**：
   - `CompactionTask` 调用 `SSTableWriter` 以满速顺序写盘 + `fsync`；在顺序带宽仅 `80–120 MB/s` 且随机寻道敏感的机械硬盘上，满速 Compaction 极易打满磁盘队列与内核脏页回写，拖垮前台 WAL 刷盘与冷读 P99；
   - 更关键的是，只读实勘发现 `ColdStorageEngine` 当前**在持有全部 16 分条写锁（`lockAllWriteStripes()`）的情况下执行完整 `CompactionTask.run()`**，且生产链路中 `FlushManager`/`MigrationScheduler` 在持有 `WALManager` `L1(backgroundTierLock.readLock)` 或 `L3(keyLock)` 时同步触发 `writeTable → compactIfNeeded`。若不先解耦锁边界，限速休眠反而会直接卡死前台读写与 `BGSAVE`！
2. **缺少开箱即用的低配慢盘长稳态浸泡验证工具**：
   - 现有 `scripts/stress-test.sh` 仅为 CI 提示占位；缺少面向 4 GB RAM / HDD VPS 的一键 5m–72h 浸泡脚本（带内容指纹防静默损坏、RSS / 堆外池 / P99 CSV 趋势判泄漏、以及可选周期性 `kill -9` 崩溃恢复全量回读校验）。

### 1.2 只读代码实勘摸出的 7 条隐性约束（红线清单）

| # | 隐性约束 | 实勘代码坐标 | 对 Wave 11D 的硬性要求 |
| :--- | :--- | :--- | :--- |
| C1 | **`ColdStorageEngine` 当前持全部 16 分条写锁执行 Compaction** | [ColdStorageEngine.java:552-640](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/ColdStorageEngine.java#L552-L640)、[L762-829](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/ColdStorageEngine.java#L762-L829) | `compactAll()`、`compactIfNeeded()`、`compactLeveled()`、`writeTable()`、`flushPendingLocked()` 均在 `lockAllWriteStripes()` 内运行 `CompactionTask.run()`。若直接限速休眠，20 MB/s 下 100 MB 合并将阻塞全部前台冷读/刷盘/快照 **5 秒**！必须先升级为 **3 阶段 Pin → 锁外限速 I/O → 重加锁原子安装**，并在 Phase 3 校验 `clearEpoch` 与 `allInputsStillPresent`（单调 `nextTableId` 天然防 ABA）杜绝并发 `clear()`/`clearToEpoch()` 后复活旧表。 |
| C2 | **`WALManager` `L1`/`L3` 持锁与单 `flushWorkers=1` 饿死风险** | [WALManager.java:595-729](../../tiering-storage/src/main/java/io/tieringkv/storage/wal/WALManager.java#L595-L729)、[FlushManager.java:27,43,62](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/FlushManager.java#L27)、[MigrationScheduler.java:274,290,316,332](../../tiering-storage/src/main/java/io/tieringkv/storage/tiering/MigrationScheduler.java#L274) | `FlushManager.flush()` 持 `L1(backgroundTierLock.readLock)`、`MigrationScheduler` 持 `L1.readLock` 与 `L3(keyLock)` 调用 `cold.writeTable()`/`cold.delete()`；而 `BGSAVE` / `FLUSHALL` 需获取 `L1.writeLock`。若限速 Compaction 在 `writeTable()` 中同步执行，不仅长时间霸占 `L1`/`L3` 锁，还会堵死唯一的 `flushWorkers=1` 线程导致 256 MiB 热层写满触发 `BackPressureController` `CRITICAL`。生产链路须由 `TieringController` 独立单线程后台执行 Compaction（与 `Flush`/`Migration` 彻底解耦）。 |
| C3 | **停机唤醒链与半成品清理** | [Main.java:340-342](../../tiering-server/src/main/java/io/tieringkv/Main.java#L340-L342)、[TieringController.java:220-250](../../tiering-storage/src/main/java/io/tieringkv/storage/tiering/TieringController.java#L220-L250)、[ColdStorageEngine.java:1302-1324](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/ColdStorageEngine.java#L1302-L1324)、[SSTableWriter.java:172-180](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/SSTableWriter.java#L172-L180) | `ShutdownManager` 先 `tiering.close()`（`shutdownNow()` 发中断），再 `cold.close()`；但单测可能直接调 `cold.close()`。因此 `ColdStorageEngine.close()` 必须在**加写锁前**置 `closing = true` + 调 `rateLimiter.cancel()`（`LockSupport.unpark` 全部休眠等待线程）+ 中断当前合并线程，且 `close()` 内的 `flushPendingLocked(false)` 禁止再启动新合并；被取消的 `CompactionTask` 退出 `try (SSTableWriter)` 时自动 `Files.deleteIfExists(path)` 清扫残表。 |
| C4 | **`SSTableWriter` 64 KiB 步长与默认 `0` 零开销** | [SSTableWriter.java:68,134-196](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/SSTableWriter.java#L68) | `SSTableWriter` 底层为 `BufferedOutputStream(rawOut, 64 * 1024)`。默认 `rateLimitMbps == 0` 时传 `null` 限速器，完全走原有无包装流（0 对象分配、0 `System.nanoTime()` 调用、0 吞吐变化）。开启限速时仅包装 `CompactionTask` 的 `SSTableWriter`（不限速 MemTable Flush 与 `BGSAVE` 快照），`ThrottledOutputStream` 置于 `BufferedOutputStream` 下层并对 `> 64 KiB` 单次直写（大 `Index`/`Bloom`）自动按 `64 KiB` 切片逐片 `acquire` + `write`，消除大块突刺。 |
| C5 | **存量构造与全部测试契约 100% 兼容** | [CompactionTest.java:72-83](../../tiering-storage/src/test/java/io/tieringkv/storage/cold/CompactionTest.java#L72-L83)、[ConsistentSnapshotFalsificationTest.java:198-222](../../tiering-storage/src/test/java/io/tieringkv/storage/snapshot/ConsistentSnapshotFalsificationTest.java#L198-L222)、`ColdStorageEngine.Config`（25+ 调用点）、`PackageBoundaryTest` | `CompactionTest.autoCompactionTriggersAtThreshold` 断言直调 `cold.writeTable()` 达阈值后表数即刻减少；因此仅当注入异步触发器（`TieringController` 生产路径）时走异步合并，未注入时（存量直调单测）仍在释放 `rwStripes` **之后**同步完成合并。全部记录类/构造器保留旧重载委托默认值，零破坏存量单测与模块边界。 |
| C6 | **Compaction 限速与 `DirectBufferPool` 真实观测缺口** | [ManagementHttpServer.java:95-167](../../tiering-server/src/main/java/io/tieringkv/observability/ManagementHttpServer.java#L95-L167)、[ServerInfoProvider.java:249-290](../../tiering-server/src/main/java/io/tieringkv/observability/ServerInfoProvider.java#L249-L290)、[DirectBufferPool.java:43-59](../../tiering-storage/src/main/java/io/tieringkv/memory/DirectBufferPool.java#L43-L59)、[AllocationTracker.java:15-28](../../tiering-storage/src/main/java/io/tieringkv/memory/AllocationTracker.java#L15-L28) | 当前 `/metrics` 与 `INFO` 均未暴露 `compaction_throttled_ms_total` 与堆外内存池指标；且 `AllocationTracker.liveBytes` 因复用未加回而在高频复用下为负值，不可作为浸泡泄漏判据。需补齐 `tieringkv_compaction_throttled_ms_total`、`tieringkv_compaction_rate_limit_mbps` 以及 `DirectBufferPool`（`allocated_bytes_total`、`pooled_bytes`、`reuses_total`）+ JDK 标准 `BufferPoolMXBean("direct")`（`tieringkv_jvm_direct_buffer_used_bytes`）指标，供 VPS 浸泡脚本直接拉取 `/metrics` 写 CSV。 |
| C7 | **4 GB HDD VPS 零外部工具依赖与防爆盘护栏** | [deploy/Dockerfile](../../deploy/Dockerfile)、[config/application.yaml](../../config/application.yaml) | 最小化 Linux VPS 通常无 `redis-cli`/`python3`/`memtier_benchmark`，且默认 `wal.shards=16 × 64 MiB` 预分配即占 `1 GiB` 磁盘。浸泡脚本须内嵌纯 JDK 25 单文件驱动（`java SoakDriver.java`，零外部客户端依赖）、支持 shaded JAR / Docker 双模式、收紧 VPS 配置（`-Xms1g -Xmx1536m`、热层 `256 MiB`、`wal.shards=4 × 16 MiB`、有界键空间循环覆写 + `df` 磁盘余量前置检查），确保 72h 持续运行绝不打爆 4 GB RAM 或根分区。 |

---

## 2. Design Options & Trade-offs（方案对比与决策点）

以下 3 项设计权衡需 Tech Lead 拍板（推荐组合 **`1 / 1 / 1`**）：

### 决策点 1：Compaction 锁解耦与生产异步调度边界

| 选项 | 方案描述 | 复杂度 | 风险 | 预期收益 | 兼容性 |
| :--- | :--- | :---: | :---: | :--- | :--- |
| **选项 1（推荐）** | `ColdStorageEngine` 全部 Compaction 升级为 **3 阶段 Pin → 锁外限速 I/O → 重加锁原子安装**（消除 `L4` 持锁休眠）；同时新增 `setCompactionTrigger(Runnable)`，由 `TieringController` 装配独立单线程 daemon `compactionPool`（`tiering-compaction-1`）单飞异步执行（彻底脱离 `L1`/`L3` 锁与 `flushWorkers=1`）；直调 `ColdStorageEngine` 无触发器时仍在释放 `rwStripes` 后同步合并 | 中低 | 低 | **绝对零持锁休眠**（不阻塞前台冷读、热写、`Flush`、`BGSAVE` 与 `FLUSHALL`）；HDD 慢速合并期间热层仍可持续 Flush 零背压抖动；`close()` `< 10 ms` 唤醒取消 | 100% 兼容 `CompactionTest`、`ConsistentSnapshotFalsificationTest` 及全部存量单测 |
| **选项 2** | 仅将 Compaction 移出 `L4(rwStripes)` 并在 `FlushManager.flush()` 释放 `L1` 后于 `flushPool` 上同步执行，不新增 `compactionPool` | 低 | 中 | 解除 `L4`/`L1` 持锁，但 20 MB/s 合并耗时数秒期间独占唯一 `flushWorkers=1`，4 GB VPS 256 MiB 热层极易打满触发 `CRITICAL` 前台写超时 | 100% 兼容单测，但低配 VPS 长稳态抗揍度不足 |
| **选项 3** | 在现有 `lockAllWriteStripes()` 内直接接入限速器 | 极低 | **高（不可行）** | 直接在全部 16 写锁内休眠数秒，严重违背红线 1，打死前台冷读 P99 | 不满足红线 |

### 决策点 2：令牌桶算法实现与观测指标范围

| 选项 | 方案描述 | 复杂度 | 风险 | 预期收益 | 兼容性 / 虚拟线程安全 |
| :--- | :--- | :---: | :---: | :--- | :--- |
| **选项 1（推荐）** | 纯 JDK `CompactionRateLimiter`（`ReentrantLock` 纳秒级记账 + **锁外 `LockSupport.parkNanos`** 休眠 + 显式活跃等待者集合实现 `cancel()` 毫秒级 `unpark`；突发上限 `clamp(rate/4, 64 KiB, 1 MiB)`；仅限流 `CompactionTask` 写路径，步长 `<= 64 KiB`）；同步在 `StorageMetrics` / `/metrics` / `INFO tiering` 暴露 `compaction_throttled_ms_total`、`compaction_rate_limit_mbps`，并在 `/metrics` 补齐 `DirectBufferPool` 与 JDK `BufferPoolMXBean("direct")` 堆外观测指标 | 低 | 极低 | 零第三方依赖；`VirtualThreadPinned = 0`；默认 `0` 时零包装零分配零开销；限速精度贴近目标 MB/s（`±10%` 内）；VPS 浸泡 CSV 获取真实非负堆外池与限速指标 | 100% 兼容既有 `/metrics` 与 `INFO` 键名（仅增量追加）；所有既有构造保留重载 |
| **选项 2** | 同时对 `Flush`（`writeTable`）与 `Compaction` 共享同一限速桶 | 低 | 中高 | 虽压低峰值写带宽，但在写突发下压慢 MemTable 排空，极易诱发前台 `BackPressureController` 超时或 `OOM` | 风险过高 |
| **选项 3** | 仅暴露 `compaction_throttled_ms_total`，不补 `DirectBufferPool` `/metrics` 指标（浸泡脚本改用外部 `jcmd VM.native_memory`） | 低 | 低 | 需要额外开启 `-XX:NativeMemoryTracking=summary`（自带 ~5% 内存与 CPU 开销），且无法直看 `DirectBufferPool` 复用与池化字节 | 观测精度不如选项 1 |

### 决策点 3：VPS 长稳态浸泡脚本驱动与崩溃校验形态

| 选项 | 方案描述 | 复杂度 | 风险 | 实用性（4 GB / Xeon E5 / HDD VPS） |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | `scripts/vps-soak-test.sh` 内嵌纯 JDK 25 单文件 RESP2 压测与校验驱动（`java SoakDriver.java`，零 `redis-cli`/`python3` 外部依赖），支持 `--duration`（默认 `5m`，支持 `30s`/`24h`/`72h`）、`--jar` / `--docker`、`--mem-limit-mb`（默认 `256`）、`--compaction-rate-mbps`（默认 `20`）、`--crash-interval`（默认 `0` 不注入，设为如 `30m`/`15s` 启用周期性 `kill -9` + 重启全量校验）；采用“每键确定性内容指纹（`key:seq:crc32c`）+ 已 ACK 预期表（区分已确认最新值与崩溃瞬间在途写旧/新值）”实现零误报、零漏报损坏捕获；每 `10s`（可配）采集 `/proc/<pid>/status` `VmRSS` + `/metrics`（堆外池、JVM Direct、MemTable、SSTable、Compaction 限速累计 ms、P50/P99、错误数）写入 `soak-metrics.csv` | 中 | 低 | **真正开箱即用**：任何装有 JDK 25（或 Docker）的 4 GB VPS 一条命令直接跑 5m 冒烟或 72h 浸泡；磁盘峰值受控 `< 1.5 GiB`；支持 WSL2 30s 快速含崩演练直接验收 |
| **选项 2** | 使用 `redis-benchmark` + `bash` 脚本轮询 `redis-cli` | 低 | 中 | 无法做每键内容指纹防静默损坏校验、无法做崩溃后全量回读对账，且多数精简 VPS 未预装 `redis-tools` |

---

## 3. Detailed Design（详细设计与并发/失败模型）

> 按推荐组合 **`1 / 1 / 1`** 详述。本波**零磁盘格式变更、零网络协议变更、零第三方新依赖**。

### 3.1 配置解析与统一覆写优先级（`CompactionRateLimitOptions`）

在 `tiering-storage` 新增 `io.tieringkv.storage.cold.CompactionRateLimitOptions`（对齐 `SstableFormatOptions` / `ColdReadOptions`）：

- **配置键名**：
  - CLI：`--compaction-rate-limit-mbps <double|int>`
  - JVM `-D`：`-Dtieringkv.storage.compaction-rate-limit-mbps=<number>`
  - ENV：`TIERING_COMPACTION_RATE_LIMIT_MBPS=<number>`
  - YAML：`storage.compaction-rate-limit-mbps`（`config/application.yaml` 注释说明默认值 `0`）
- **优先级红线**：严格遵循 **`显式编程构造参数 > CLI > JVM -D > ENV > YAML > 默认 0`（0 = 不限速）**。
- **Fail-Closed 校验**：负数、`NaN`、`Infinity` 或非法数字字符串在启动与配置解析阶段立即抛 `IllegalArgumentException` 拒绝启动；`0` 表示不限速；正数转换为 `long rateBytesPerSec = Math.max(1L, Math.round(mbps * 1024.0 * 1024.0))`（支持小数如 `0.5 MB/s` 便于单测与超慢盘精确限速，上限夹紧避免 `long` 溢出）。

### 3.2 纯 JDK 令牌桶限速器（`CompactionRateLimiter`）

在 `tiering-storage` 新增 `io.tieringkv.storage.cold.CompactionRateLimiter`：

1. **核心常量与字段**：
   - `DEFAULT_CHUNK_BYTES = 64 * 1024`（`64 KiB` 单次限速步长）；
   - `rateBytesPerSec`（`long`，`> 0`）；
   - `burstBytes = Math.clamp(rateBytesPerSec / 4L, DEFAULT_CHUNK_BYTES, 1024L * 1024L)`（兼顾短突发平滑与长流精确限速；单次小表写出不无谓阻塞，多 MB 合并迅速收敛至目标速率）；
   - `private final ReentrantLock lock = new ReentrantLock();`（**仅包裹纯内存算术 `< 100 ns`，绝不跨 `parkNanos` 持有，零 `synchronized` 杜绝虚拟线程钉死**）；
   - `private double storedPermits;`、`private long nextFreeNanos;`（基于单调时钟 `System.nanoTime()`）；
   - `private volatile boolean cancelled;` + `private final Set<Thread> waiters = ConcurrentHashMap.newKeySet();`；
   - `private final LongAdder throttledNanos = new LongAdder();`、`private final LongAdder acquiredBytes = new LongAdder();`。
2. **`acquire(int bytes)` 无锁休眠与毫秒级取消唤醒算法**：
   - 预检 `if (cancelled || Thread.currentThread().isInterrupted()) throw new CompactionCancelledException(...)`；
   - 记账阶段（持有 `ReentrantLock` `< 100 ns`）：按 `now = System.nanoTime()` 补充自上次记账以来累积的令牌（上限 `burstBytes`），扣减本次 `bytes`，计算需要等待的 `waitNanos`（若令牌足够则 `waitNanos = 0`），立即释放 `ReentrantLock`；
   - 休眠阶段（**零锁持有**）：若 `waitNanos > 0`：
     - 记录 `sleepStart = System.nanoTime()`；
     - 循环 `long remaining = deadline - System.nanoTime()` 至 `<= 0`：
       - `waiters.add(current)`；
       - 双检 `if (cancelled || current.isInterrupted())` → 清理 `waiters` 并立即抛 `CompactionCancelledException`；
       - `LockSupport.parkNanos(Math.min(remaining, 50_000_000L))`（单次 park 上限 50 ms 作为二次兜底，实际 `cancel()` 会直接 `unpark` 做到 `< 1 ms` 瞬时唤醒）；
       - `finally { waiters.remove(current); }`；
     - 累加真实休眠耗时 `throttledNanos.add(Math.max(0L, System.nanoTime() - sleepStart))`（若注入了 `LongConsumer onThrottledNanos` 回调，实时同步给 `StorageMetrics`）；
   - 记账 `acquiredBytes.add(bytes)`。
3. **`cancel()` 幂等瞬时唤醒**：
   - `cancelled = true;`
   - 遍历 `waiters` 对每个等待线程执行 `LockSupport.unpark(t)`，保证无论限速设得多低（如 `1 MB/s`），停机信号到达后 `< 5 ms` 内立即唤醒并中止。

### 3.3 `SSTableWriter` 与 `CompactionTask` 接入（默认 `0` 零开销）

1. **`SSTableWriter`**：
   - 保留现有 5/6 参构造不变，新增 7 参构造（增加可空 `CompactionRateLimiter rateLimiter`）；
   - 若 `rateLimiter == null`：`this.out = new BufferedOutputStream(rawOut, 64 * 1024)`（**与原代码 100% 逐字节一致，零额外包装、零分配、零 `nanoTime()`**）；
   - 若 `rateLimiter != null`：`this.out = new BufferedOutputStream(new ThrottledOutputStream(rawOut, rateLimiter, 64 * 1024), 64 * 1024)`：
     - `ThrottledOutputStream.write(byte[] b, int off, int len)` 将任意大于 `64 KiB` 的写入（如超大 `Index`/`Bloom` 直接绕过 `BufferedOutputStream` 缓冲时）切片为 `<= 64 KiB` 的块，每块先 `rateLimiter.acquire(chunk)` 再 `delegate.write(b, pos, chunk)`；
     - 一旦抛出 `CompactionCancelledException`（继承 `IOException`），外层 `try (SSTableWriter writer = ...)` 自动触发 `SSTableWriter.close()` 删除未完成的 `.sst` 文件（`Files.deleteIfExists(path)`），不留任何孤儿半成品文件！
2. **`CompactionTask`**：
   - 保留原有 3/4 参构造，新增重载接收可空 `CompactionRateLimiter` 与 `BooleanSupplier cancelSignal`；
   - 在 `while (merged.hasNext())` 合并主循环内每 `256` 条条目检查一次 `cancelSignal.getAsBoolean() || Thread.currentThread().isInterrupted()`，即使处于纯读取/跳过墓碑阶段也能在毫秒级响应停机取消。

### 3.4 `ColdStorageEngine` 三阶段无锁 Compaction 与 `TieringController` 异步触发

严格维护 `ADR-0376` 7 层无环锁序（`L1(backgroundTierLock) -> L2(checkpointLock) -> L3(keyLocks) -> L4(ColdStorageEngine.rwStripes)`）：

1. **三阶段协议（`compactAll()`、`compactIfNeeded()`、`compactLeveled()` 统一采用）**：
   - **Phase 1（持有 `L4` 写锁，微秒级）**：
     - 检查 `if (closed || closing)` 返回 `null`；
     - 检查阈值（`compactIfNeeded`：`tables.size() < config.compactionThreshold()`；`compactAll`：`tables.size() < 2`）不满足直接返回 `null`；
     - 单飞 CAS `if (!compacting.compareAndSet(false, true)) return null;`（防并发合并碰撞）；
     - 快照 `inputs`、`long outputId = nextTableId++`、`long capturedClearEpoch = this.clearEpoch`、对每个 `input.id()` 递增 `readerPins`（防并发 `clear`/`clearToEpoch` 删除正在读的输入 `.sst`）；
     - 记录 `activeCompactionThread = Thread.currentThread()`；
     - **立即释放 `L4` 写锁**。
   - **Phase 2（零锁、零 `synchronized`）**：
     - 若配置了 `compactionRateLimitBytesPerSec > 0`，使用实例级 `CompactionRateLimiter`（绑定到 `StorageMetrics.recordCompactionThrottledNanos` 回调）；否则传 `null`；
     - 执行 `SSTableMeta output = new CompactionTask(config, inputs, outputId, dropTombstones, limiter, this::isClosingOrClosed).run();`；
     - 若抛 `CompactionCancelledException`（停机/取消触发）：安静记录并返回 `null`（`SSTableWriter` 已删残表），进入 `finally` 释放 `readerPins` 与 `compacting`；
     - 若抛其他 `IOException`（如 `ENOSPC`/`EROFS`）：原样抛出（Fail-Closed，绝不污染 `tables` 或 `Manifest`），并在 `finally` 释放 `readerPins` 与 `compacting`。
   - **Phase 3（持有 `L4` 写锁，微秒级）**：
     - 原子校验：`boolean valid = !closed && !closing && this.clearEpoch == capturedClearEpoch && allInputsPresentLocked(inputs);`
     - 若 `!valid`：静默 `Files.deleteIfExists(output.path(config.directory()))` 丢弃过时输出，绝不写入 `Manifest`、绝不复活已 `clear` 数据；
     - 若 `valid`：调用现有 `installCompaction(output, inputs)`（天然将 `output` 精确插在 `maxInputIndex`，保留 Phase 2 期间新写入的更新表在后！）+（`compactLeveled` 时 `leveled.promoteMerged(...)`）+ `notifyCompaction(...)`；
     - `finally`（始终在 `L4` 写锁保护下）：释放 `inputs` 的 `readerPins`、调 `cleanupRetiredLocked()`、清 `activeCompactionThread = null`、置 `compacting.set(false)`；
     - 若存在异步触发器且 `!closing && !closed && tables.size() >= config.compactionThreshold()`，重新异步调度一次追平积压表。
2. **`writeTable()` / `put()` / `flushPending()` 彻底退出写锁后触发合并**：
   - 在 `L4` 写锁内仅完成写表/刷 `pending` 与 `Manifest.write` 并记录 `boolean shouldCompact = tables.size() >= config.compactionThreshold()`；
   - **释放 `L4` 写锁后**：
     - 若配置了 `asyncCompactionTrigger`（由 `TieringController` 装配至单线程 daemon `compactionPool("tiering-compaction")` 并带 `AtomicBoolean compactionScheduled` 合批去重）：非阻塞提交异步合并（耗时 `< 1 µs`，绝不持有 `L1`/`L3`/`L4` 锁，绝不阻塞 `flushWorkers=1` 或 `migrationWorkers`）；
     - 否则（直调 `ColdStorageEngine` 单测）：锁外同步调用 `compactIfNeeded()`，100% 兼容 `CompactionTest.autoCompactionTriggersAtThreshold`。
3. **`ColdStorageEngine.close()` 瞬时唤醒停机**：
   - 置 `closing = true`；
   - 调 `compactionRateLimiter.cancel()`（立刻 `unpark` 休眠等待线程）并对 `activeCompactionThread` 发 `interrupt()`；
   - 随后加 `L4` 写锁，执行 `flushPendingLocked(false)`（**停机阶段不触发新 Compaction**）、关闭全部 `readers`、`cleanupRetiredLocked()`、置 `closed = true` 并解锁；
   - 在 `TieringController.close()` 中先调 `cold.cancelCompaction()` 再关闭 `compactionPool` / `flushPool` / `migrationPool`，实现全链路 `< 10 ms` 优雅退出。

### 3.5 可观测性指标补齐（`/metrics` 与 `INFO`）

1. **Compaction 限速指标**：
   - `StorageMetrics` 新增 `LongAdder compactionThrottledNanos` 与 `volatile double compactionRateLimitMbps`（`recordCompactionThrottled(long nanos)` / `setCompactionRateLimitMbps(double)`）；
   - Prometheus `/metrics`（[ManagementHttpServer.java](../../tiering-server/src/main/java/io/tieringkv/observability/ManagementHttpServer.java)）：
     - `tieringkv_compaction_throttled_ms_total`（counter，累计限速休眠毫秒数，浮点/整数毫秒，严格单调递增）
     - `tieringkv_compaction_rate_limit_mbps`（gauge，生效限速上限 MB/s，`0` 表示不限速）
   - `INFO tiering`（[ServerInfoProvider.java](../../tiering-server/src/main/java/io/tieringkv/observability/ServerInfoProvider.java)）：
     - `tiering_compaction_throttled_ms_total`
     - `tiering_compaction_rate_limit_mbps`
2. **堆外 `DirectBufferPool` 与 JVM Direct 观测指标（供 VPS 浸泡脚本精准判泄漏）**：
   - `DirectBufferPool` 新增 `pooledBytes()`（汇总 5 个桶当前 `bucketSizes[i] * SIZE_CLASSES[i]`，O(1) 无锁）并由 `MemoryPool` 透出；
   - `ManagementHttpServer` 新增可选 `MemoryPool` 参数（保留 7/8 参旧构造完全兼容）并输出：
     - `tieringkv_direct_pool_allocated_bytes_total`（counter，累计新鲜 `allocateDirect` 字节 — 稳态无泄漏时收敛持平）
     - `tieringkv_direct_pool_pooled_bytes`（gauge，池内当前缓存字节 — 理论硬上限 `21.8 MiB`）
     - `tieringkv_direct_pool_reuses_total`（counter，堆外缓冲复用次数）
     - `tieringkv_jvm_direct_buffer_used_bytes`（gauge，源自 JDK `ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)` 的 `"direct"` 池真实在用字节，覆盖 `DirectBufferPool` + Netty 堆外内存，杜绝 `AllocationTracker.liveBytes` 复用负值假象）。

### 3.6 4 GB RAM / Xeon E5 / HDD VPS 专用长稳态浸泡脚本（`scripts/vps-soak-test.sh`）

1. **默认低配慢盘安全预设（全部可通过 CLI 参数覆盖）**：
   - JVM：`-Xms1g -Xmx1536m -XX:+UseZGC -XX:+AlwaysPreTouch`（留足 ~2.5 GB 给 OS Page Cache、Netty Direct 内存与内核缓冲，避免 4 GB VPS 触发 Linux OOM Killer）；
   - 服务端配置（脚本自动生成至 `<work-dir>/soak-server.yaml`）：
     - `memory.limit`: `268435456`（`256 MiB`，支持 `--mem-limit-mb 256|512` 持续触发真实 Flush + Compaction）
     - `storage.compaction-rate-limit-mbps`: `20`（`--compaction-rate-mbps`，同步测试限速开关）
     - `wal.fsync-policy`: `EVERY_SEC`、`wal.shards`: `4`、`wal.max-segment-bytes`: `16777216`（16 MiB，4×16 MiB 仅 64 MiB 预分配，保护小容量 VPS 根盘）
     - `cache.block-size`: `2048`（约 8–16 MiB 堆外热块）
     - `observability.management-port`: `19100`（暴露 `/healthz`、`/readyz`、`/metrics`）
   - 有界键空间：`--keys 200000`、`--value-bytes 2048`（约 `400 MiB` 逻辑热+冷工作集，循环覆写 + `20%` 写 / `75%` 读 / `5%` 删，磁盘总占用稳定 `< 1.5 GiB`；启动前自动 `df` 检查至少预留 `2 GiB` 可用空间，不足时拒绝启动或需显式 `--skip-disk-check`）。
2. **三大核心能力（零 `redis-cli` / 零 `python3` 外部依赖，纯 `bash` + `curl` + JDK 25 单文件 `SoakDriver.java`）**：
   - **① 内容指纹校验防静默损坏**：每次写入编码确定性载荷 `SOAKV1:<keyId>:<seq>:<crc32c>:<deterministic-padding>`；每次 `GET` 返回非 `nil` 时实时重算 `CRC32C` 与 `<keyId>` 归属校验，并对已 ACK 键验证 `seq >= expectedAckSeq`（单调不回退），任何 1 字节篡改或版本倒退立即记录 `CORRUPTION` 详情并置非零退出码；
   - **② 周期性 CSV 泄漏与尾延迟遥测（`<work-dir>/soak-metrics.csv`）**：每 `--sample-interval`（默认 `10s`）记录时间戳、进程 `VmRSS (KiB)`、JVM Heap Used、`tieringkv_jvm_direct_buffer_used_bytes`、`tieringkv_direct_pool_allocated_bytes_total`、`tieringkv_direct_pool_pooled_bytes`、`tieringkv_memory_used_bytes`、`tieringkv_cold_sstables`、`tieringkv_cold_disk_bytes`、`tieringkv_compaction_total`、`tieringkv_compaction_throttled_ms_total`、当期吞吐 `ops/s`、当期 `p50_ms` / `p99_ms` / `p999_ms`、累计 `errors` 与 `corruptions`；结束时输出汇总摘要（含首末半程 RSS/Direct 增长趋势与 P99 统计）；
   - **③ 可选周期性 `kill -9` 崩溃注入与重启全量回读对账（`--crash-interval`）**：启用时（如 `--crash-interval 30m`，冒烟 `--crash-interval 12s`），先发 `PAUSE` 信号让驱动冻结写并落盘已 ACK 键状态表（区分 `confirmedSeq` 与崩溃瞬间在途 `inflightSeq`），随即 `kill -9 <server-pid>` 强杀服务端，拉起新实例等待 `/readyz` 返回 `200`，执行**全量已写入键回读一致性校验**（若 `fsync-policy=ALWAYS` 则严格断言 `seq == confirmedSeq`；若默认 `EVERY_SEC` 则断言全量指纹 100% 合法无损坏、且绝不复活已确认删除的久远键、并统计最多最近 1s WAL 窗口的恢复覆盖率），校验通过后无缝恢复压测直至满时长。

---

## 4. Kill Switch & Rollback Plan（开关与一键回退）

| 能力 | 配置与优先级 | 默认值 | 回退行为 |
| :--- | :--- | :---: | :--- |
| **Compaction 写入令牌桶限速** | 构造参数 > CLI `--compaction-rate-limit-mbps` > JVM `-Dtieringkv.storage.compaction-rate-limit-mbps` > ENV `TIERING_COMPACTION_RATE_LIMIT_MBPS` > YAML `storage.compaction-rate-limit-mbps` | **`0`**（不限速） | 任意一层设为 `0` 即完全退回无包装 `BufferedOutputStream`，零对象分配、零 `nanoTime()`、零吞吐影响；无需迁移或重做任何磁盘文件 |

---

## 5. Falsification Test Plan（对抗性证伪测试计划）

新增专项证伪测试 `tiering-storage/src/test/java/io/tieringkv/storage/cold/Wave11DCompactionRateLimiterFalsificationTest.java` 与服务端/脚本回归：

1. **写入速率精度证伪**：
   - 生成多张不可压缩高熵随机载荷 SSTable（如总输出 `~4–6 MiB`，避开 LZ4 压缩把输出缩成几十 KiB 导致测不出限速！），设定 `compactionRateLimitMbps = 4.0`（或 `5.0 MB/s`），执行 `compactAll()`：
   - 断言实际耗时落在理论值合理窗口内（计入 `burstBytes` 后吞吐误差控制在 `±20%` 以内，严格低于无限制全速）；
   - 断言 `compactionThrottledNanos > 0` 且 `StorageMetrics` / `ManagementHttpServer` (`/metrics`) / `ServerInfoProvider` (`INFO tiering`) 精确暴露 `tieringkv_compaction_throttled_ms_total > 0` 与 `tieringkv_compaction_rate_limit_mbps`。
2. **前台零阻塞 + 零虚拟线程钉死证伪（红线 1）**：
   - 设定极慢限速（如 `1.0 MB/s` 对 `~2 MiB` 随机数据合并耗时 `~1.5–2.0 s`），同时在合并进行期间（监测 `cold.isCompacting() == true` 后）：
     - 8 条虚拟线程（`Thread.ofVirtual()`）并发高频执行前台冷读 `cold.get()` / `cold.readLiveValue()`、写新表 `cold.writeTable()` 与 `cold.acquireSnapshotPin()`；
     - 断言单次前台冷读最大延迟 `< 50 ms`（证明绝对没有被 2 秒的 Compaction 阻塞 `rwStripes`！）且 0 异常、0 数据错误；
     - 结合并发 `cold.clear()` / `cold.clearToEpoch()` 与限速合并交错，验证 Phase 3 准确丢弃过时输出，绝不复活已清空数据，且 `activePinCount() == 0`、`retiredReaderCount() == 0`、无残留孤儿 `.sst`。
3. **停机信号毫秒级唤醒退出证伪（红线 2）**：
   - 设定超低限速（`0.25 MB/s`，若不唤醒正常需耗时 `> 8 s`）启动后台线程执行 `compactAll()`，待进入限速休眠（`compacting == true` 且 `throttledNanos > 0`）后：
     - 场景 A：主线程调用 `cold.close()` → 断言 `close()` 与后台合并线程均在 **`< 200 ms`** 内退出，且磁盘上无半成品 `.sst` 残留；
     - 场景 B：直接对合并线程发 `Thread.interrupt()` → 断言 **`< 200 ms`** 内干净中止并清理半成品 `.sst`，原旧表数据 100% 完整可读。
4. **默认 `0` 零开销与配置优先级 / Fail-Closed 证伪（红线 3）**：
   - 校验 `CLI > -D > ENV > YAML > 默认 0` 全部 5 级覆写优先级；
   - 校验负数（`-1`）、`NaN`、`abc` 等非法值在 `CompactionRateLimitOptions` 与 `TieringConfig.validate()` 严格 Fail-Closed 抛 `IllegalArgumentException`；
   - 校验默认 `0` 时 `SSTableWriter` 限速器为 `null`、`compactionThrottledNanos == 0`、吞吐无回退；
   - 校验 `ManagementHttpServer` 新增的 `tieringkv_direct_pool_*` 与 `tieringkv_jvm_direct_buffer_used_bytes` 输出非负精确值。
5. **VPS 浸泡脚本 WSL2 实盘冒烟验收**：
   - 在 WSL2 原生 `ext4` 上实跑 `scripts/vps-soak-test.sh --duration 45s --mem-limit-mb 8 --keys 20000 --value-bytes 1024 --compaction-rate-mbps 10 --crash-interval 20s --sample-interval 5s`，验证：
     - 持续触发真实 Flush + 限速 Compaction（CSV 中 `compaction_total >= 1` 且 `compaction_throttled_ms_total > 0`）；
     - 经历真实 `kill -9` 崩溃重启并完成全量回读指纹校验（`corruptions == 0`、`errors == 0`）；
     - CSV 字段齐全、`VmRSS` 与 `DirectBufferPool` 平稳无泄漏，退出码 `0`。

---

## 6. Quantified Go/No-Go Gate & Validation Commands（量化验收门禁）

| 验收维度 | 量化 Go/No-Go 门禁 |
| :--- | :--- |
| **Compaction 限速精度** | 多 MB 不可压缩合并在 `5 MB/s` / `20 MB/s` 下实际写入速率贴近设定上限（计入突发桶误差 `±15%–20%` 内） |
| **前台零阻塞与零钉死** | 慢速限速合并期间前台冷读 P99 **`< 5 ms`**（零秒级毛刺）、`BGSAVE`/`FLUSHALL` 不被合并阻塞、`jdk.VirtualThreadPinned (>= 20 ms) = 0` |
| **优雅停机唤醒** | `0.25 MB/s` 慢合并中被 `close()` / `interrupt()` 唤醒退出 **`< 200 ms`**，半成品 `.sst` 100% 清理 |
| **默认 `0` 零回归** | WSL2 3 轮交替 A/B（`A = develop @ 84ed14f4` vs `B = Wave 11D` 默认 `0`）：单机 `SA_HOT_GET` / `SA_COLD_GET_ZIPF` 与 `Compaction` 零回退（`>= 97%` 基线）、`errors = 0`、`VirtualThreadPinned = 0`；并附带一组 `0 MB/s` vs `20 MB/s` 限速对比实测 |
| **VPS 浸泡脚本实测** | WSL2 含 `kill -9` 崩溃注入实盘冒烟全绿：`corruptions = 0`、CSV 遥测完整、`compaction_throttled_ms_total > 0`、`shellcheck` / `bash -n` 零语法错误 |
| **全量回归与远端 CI** | 精确 `HEAD` 4 模块全量非 benchmark 单测 100% 通过、`SpotBugs High = 0`、`JaCoCo` 4/4 达标、0 新增第三方依赖；`--no-ff` 合入 `develop` 后远端 Linux CI **26/26 全绿** |

---

## 7. Proposed Atomic Commit Plan（待批准后按此顺序切分支实施）

建议分支：`feat/v7.2-wave11d-compaction-rate-limiter-and-vps-soak`

1. `feat(storage)`: 新增纯 JDK `CompactionRateLimitOptions` 与 `CompactionRateLimiter`（64 KiB 步长、锁外 `LockSupport.parkNanos`、`cancel()` 瞬时唤醒），改造 `SSTableWriter`（默认 `0` 零包装）、`CompactionTask` 与 `ColdStorageEngine` 三阶段无锁 Compaction + `TieringController` 单线程异步合并解耦与 `StorageMetrics` 限速计数。
2. `feat(server)`: `TieringConfig` / `Main` / `application.yaml` 接入 `storage.compaction-rate-limit-mbps`（CLI / `-D` / ENV / YAML 5 级优先级与 Fail-Closed 校验），并在 `ManagementHttpServer`（`/metrics`）与 `ServerInfoProvider`（`INFO tiering`）暴露 `compaction_throttled_ms_total`、`compaction_rate_limit_mbps` 及 `DirectBufferPool` / `BufferPoolMXBean("direct")` 堆外指标。
3. `test(storage,server)`: 落地 `Wave11DCompactionRateLimiterFalsificationTest`（速率精度、前台并发冷读零阻塞、并发 `clear()`/`clearToEpoch()` 不复活、`close()`/`interrupt()` 毫秒级唤醒清残表、默认 `0` 零开销、配置优先级与 `/metrics`/`INFO` 断言）。
4. `feat(ops)`: 落地 `scripts/vps-soak-test.sh`（4 GB RAM / Xeon E5 / HDD VPS 专用长稳态浸泡套件，含内嵌纯 JDK 25 指纹压测驱动、CSV 泄漏遥测与可选 `kill -9` 崩溃回读校验），在 WSL2 完成含崩溃实盘冒烟 + 默认 `0` 零回退与 `20 MB/s` 限速 A/B 验证，归档 `docs/benchmark/v7.2.0-wave11d-report.md` 并将 `ADR-0402` 更新为 `Accepted`。

---

## 8. Implementation Finalization Notes（实现定稿与实盘浸泡加固记录）

1. **红线 1 与红线 2 全量闭环**：
   - Phase 3 并发失效（`closed || closing || clearEpoch` 变化 || `!allInputsPresentLocked(inputs)`）或安装异常时，在 `finally` 中立即 `Files.deleteIfExists(output.path(...))` 删除新 `.sst`，零孤儿文件泄漏；
   - `TieringController.close()` 严格先停 `compactionPool` 并调用 `cold.cancelCompaction()` 唤醒限速等待线程，再关闭其余组件与 `ColdStorageEngine`，实测 `0.2 MB/s` 超慢合并下停机唤醒耗时 **`< 200 ms`**。
2. **令牌桶突发上限精调**：突发桶上限收敛至 `clamp(rate / 8, 64 KiB, 256 KiB)` 且初始预置 1 步长（`64 KiB`），使多 MB 不可压缩合并在 `20.0 MB/s` 目标下 3 轮中位实际速率精准贴合 **`19.37 MB/s`（`-3.1%`）**。
3. **实盘浸泡揪出并根治 2 项跨层一致性 P0 缺陷（`fbcccc83`）**：
   - `ColdStorageEngine.writeTable()` 写入新 SSTable 前先 `flushPendingLocked(false)` 排空较早 `pending`（含历史 `cold.delete` 墓碑），保持冷层写入严格时间单调序；
   - `ColdStorageEngine` 新增严格无环 `L1.5(demotionLock)`（锁序 `L1 -> L1.5 -> L2 -> L3 -> L4`，绝不阻塞前台读写与后台 Compaction）串行化 `FlushManager` 与 `MigrationScheduler` 降级写，并为 `FlushManager` 逐键清理补齐 `L3(keyLock)`，彻底消除并发物理移除误判 `latest == null` 错写冷墓碑及冷表乱序问题。
