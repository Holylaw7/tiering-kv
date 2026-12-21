# ADR-0405: 低内存冷盘 I/O（`pread` + FFM `posix_fadvise` + 懒加载 + 有界 `BlockCache`）、自适应 Compaction 与 `--profile=compact`（`v7.3.0` / Stage 3）

- **状态**：Accepted（已按 `GO: 1 / 1 / 1 / 1 / 1` 与 4 条补充红线完成全量实施与双云 + WSL2 A/B & JFR 验收，待审阅后 `--no-ff` 合入 `develop`）
- **日期**：2026-12-21
- **目标版本**：`v7.3.0`（Stage 3 — Low-Footprint `1C1G` 突围与公开发布线）
- **基线提交**：`develop @ e0a899b4`（Stage 1 `ADR-0403` + Stage 2 `ADR-0404` + 两层治理规则已合入，远端 Linux CI **26/26 全绿**）
- **实施分支与验证提交**：`feat/v7.3.0-low-footprint-cold-io-and-adaptive-compaction`（代码终态 `d736f0a9`；详见 [v7.3.0-stage3-report.md](../benchmark/v7.3.0-stage3-report.md)）
- **关联决策**：
  - [ADR-0026](ADR-0026-sstable-io-strategy.md) / [ADR-0028](ADR-0028-block-cache-strategy.md)（SSTable I/O 与 BlockCache）
  - [ADR-0350](ADR-0350-durability-and-enospc-fail-closed.md)（持久性与 `ENOSPC` Fail-Closed）
  - [ADR-0370](ADR-0370-cold-live-count-snapshot.md)（冷层 `liveCount` 快照机制）
  - [ADR-0376](ADR-0376-consistent-physical-snapshot.md)（7 层无环锁序 `L1..L5b` 与 `ColdSnapshotPin`）
  - [ADR-0392](ADR-0392-jdk25-lts-baseline-and-compact-headers.md) / [ADR-0393](ADR-0393-centralized-iouring-direct-wal.md)（JDK 25 LTS 与纯标准 Java 25 FFM 安全降级范式）
  - [ADR-0396](ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md) / [ADR-0397](ADR-0397-blocked-bloom-footer-v2-block-v2-lz4-and-blockcache-rwlock.md) / [ADR-0401](ADR-0401-resp2-fast-command-pipeline-and-cold-read-zero-copy.md)（4 KiB 堆外池、Block v2 LZ4、16 分条悲观 `StampedLock` 与 `P0-10` 零堆外 UAF）
  - [ADR-0402](ADR-0402-compaction-rate-limiter-and-vps-soak-suite.md)（Wave 11D 3 阶段无锁 Compaction 与令牌桶限速）

---

## 1. Context & Verified Baseline（实测基线与只读源码实勘）

### 1.1 `v7.2.1` 云端实测基线（直接锚定 Stage 3 六大靶点）

所有量化问题均来自 `docs/benchmark/v7.2.1/` 归档实测报告，零猜想：

| 靶点 | 实测报告 | 实测基线数据 | 根因定位（源码坐标） |
| :--- | :--- | :--- | :--- |
| **1. 全量 `mmap` 导致 1:1 RSS 爬升与 `1C1G` 页缓存悬崖** | Report 02 / 03 | NMT 实测 `.sst` 全量 `mmap` 占 `616 MiB`（`24.0%` RSS）；500k 24h 合并双份映射峰值 RSS 达 **`3,802 MiB`**；`1C1G`（`MemoryMax=1G / Swap=0`）在 **`cold = 363 MiB`** 撞崖，吞吐暴跌 **`-94%`**（`25K → 1.0–2.6K ops/s`）、P99 飙升 **`150×`**（`0.65 → 128 ms`） | `Main.java:144-148` 硬编码 `useMmap = true`；`ColdStorageEngine.java:1234-1236` 走 `MmapSSTableReader.open()`；`MappedFile.java:29` 对整张 `.sst` 做 `channel.map(READ_ONLY, 0, size)`；写/合并/扫描路径零 `posix_fadvise(DONTNEED)` 提示 |
| **2. 启动双次全冷盘扫块（RTO `9.36s` / 启动空载 RSS `1,738 MiB`）** | Report 05 / 10 | ESSD `817 MiB` 冷启动 RTO **`9.36s`**、空载 RSS **`1,738 MiB`**（`= 921 JVM + 817 全冷数据`）；HDD `534 MiB` RTO **`13.49s`**、空载 RSS **`1,472 MiB`**；且运行期每写必扫 | **实勘揪出两颗隐藏全扫炸弹**：① `ColdStorageEngine.java:332-339` 构造内同步调用 `refreshLiveCount()` → `iterator()` 逐块解码全部 `.sst`；更致命的是 `ColdStorageEngine.java:529-551` 后台 `cold-live-count-refresher` **每 1 秒在任意冷写后再次全量扫描解码全部 `.sst`**；② `Main.java:221` 无条件调用 `VectorIndexSyncStorageEngine.rehydrateFromStorage()`（`VectorIndexSyncStorageEngine.java:401-420`），即使零向量键仍遍历 `UnionStorageIterator(hot, cold)` **二次全扫所有冷盘 `.sst` 数据块** |
| **3. `BlockCache` 仅限块数不限字节** | Report 03 / 源码 | 现有 `CachePolicy(int capacity)` 仅按块数限容（`application.yaml:49` 默认 `1024` 块）；遇 `64 KiB–1 MiB` 大值单条目块时堆外内存可暴涨至 `128–1,024 MiB` | `CachePolicy.java:4` 无 `maxBytes` 字段；`BlockCache.java:323-328` 仅检查 `index.size() >= capacity`，且单块超大时不绕过缓存，可直接洗空整分片 |
| **4. 静态 `20 MB/s` Compaction 限速与迟滞 L0 合并（`sst >= 8`）** | Report 01 / 02 | 4C8G ESSD 500k 24h 中静态 `20 MB/s` 致合并线程 **`51.18%`（`12.28h`）处于休眠**，`sst` 积压至 **`13` 张**（`1,427–1,637 MiB`），触发 **`300.000 ms` Write Stall**（吞吐跌至 `1,652 ops/s`，24h 均速降 `-31%`），而同期云盘仅用 `27%` 带宽（`38–48 / 178 MB/s`） | `ColdStorageEngine.java:89` 默认 `compactionThreshold = 8`；`CompactionRateLimiter.java:30,50-56` 为静态固定速率令牌桶；`WALWriter.java:29-31,151-180` 仅统计全局累计 `fsyncTotalNanos`/`fsyncMaxNanos`，无滑动窗口 `walFsyncP99` 供动态刹车 |
| **5. 90% 删除后单个 `50.7 MiB` 冷 SST 长期滞留不回收** | Report 10 | 删除 90% 键（活数据仅 `4.9 MiB`）后冷层滞留 **`50.7 MiB`**（`sst=1`，追加 5K 写后 `sst=3` 仍占 `57.4 MiB`） | `ColdStorageEngine.java:607-624` 墓碑落在 `pending`（`22.5K` 条约 `~2.2 MiB < 4 MiB pendingThresholdBytes`）或落为小墓碑表（`sst=2..3 < threshold=8`）；`SSTableWriter.java:95-107` 未统计 `tombstoneCount`；`ColdStorageEngine.java:1005-1010` 硬要求 `tables.size() >= threshold && tables.size() >= 2`，导致高墓碑占比与单表内墓碑均永不触发合并 |
| **6. 默认 JVM 底噪过高与 CLI `--key=value` 缺口** | Report 03 / 07 | 默认 ZGC（无 `MALLOC_ARENA_MAX`）不可回收底噪 `~690 MiB`；Report 07 实测 **`MALLOC_ARENA_MAX=2` + G1GC 紧凑参数** 零代码将不可回收底噪腰斩至 **`326 MiB`**（空载 `103 MiB`，总 RSS `559 MiB`），混合吞吐反而 `+6.7%` | `deploy/Dockerfile:38`、`deploy/helm/tiering-kv/values.yaml:24`、`scripts/vps-soak-test.sh:1133-1142` 默认 ZGC 且均未注入 `MALLOC_ARENA_MAX=2`；`Main.java:458-469` 的 `parseArgs()` 仅支持 `--k v` 空格对，**不支持 `--profile=compact` / `--cold-io-mode=pread` 等号语法** |

### 1.2 只读实勘额外揪出的 5 条隐性约束（含 `Wave11D` 中断抖动根因）

| # | 隐性约束 / 隐患 | 精确源码坐标 | 对 Stage 3 设计的硬性约束 |
| :--- | :--- | :--- | :--- |
| **H1** | **`Wave11DCompactionRateLimiterFalsificationTest` 既有中断时序抖动的 4 处真实根因** | `SSTableWriter.java:187-195`<br>`DiskIterator.java:33-39`<br>`CompactionTask.java:56-92`<br>`CompactionRateLimiter.java:141-172`<br>`ColdStorageEngine.java:941-958` | ① `SSTableWriter.close()` 在 `!finished` 取消路径仍调用 `out.close()`（`BufferedOutputStream.close()` 先 `flush()` 把残余缓冲写进 `ThrottledOutputStream` → 再次调 `limiter.acquire()` 抛二次 `CompactionCancelledException` 并可能跳过 `rawOut.close()` 致 Windows `Files.deleteIfExists` 失败）；② `Thread.interrupt()` 若命中 `DiskIterator` 的 `FileChannel.read()` 或 `writer.finish()` 的 `force(true)`，NIO 抛 `ClosedByInterruptException`，被 `DiskIterator:38` 错包为 `ColdCorruptionException` 绕过 `executeCompaction:941` 的取消捕获；③ `CompactionRateLimiter:163-169` 仅在整段休眠结束的 `finally` 才更新 `throttledNanos`，导致测试的 `waitUntilCompactingAndThrottled` 在线程**刚醒来执行无保护 I/O 或最后一块写盘时**才发中断；④ 取消后未清理中断位可能污染 Phase 3 清理。四处根治即可 100% 消除抖动，**零弱化断言**。 |
| **H2** | **Java 25 FFM `posix_fadvise` 零 `--add-opens` 与 Linux `mm/fadvise.c` 页对齐陷阱** | `pom.xml:284`<br>`deploy/Dockerfile:38`<br>`IoUringNative.java:249-279` | 全仓仅传 `--enable-native-access=ALL-UNNAMED`，**未传 `--add-opens java.base/java.io=ALL-UNNAMED`**，因此不可通过反射读取 `FileDescriptor.fd`。由于 Linux `posix_fadvise` 作用于 inode 的 `address_space`（页缓存），直接通过标准 FFM 调用 libc `open(path, O_RDONLY \| O_CLOEXEC)` → `posix_fadvise(fd, off, len, POSIX_FADV_DONTNEED=4)` → `close(fd)` 即可做到**零反射、零 `--add-opens`、零 JNI、零额外常驻 FD**！同时 Linux `mm/fadvise.c` 对部分区间 `DONTNEED` 会将 `start` 向上取整至页边界、`end` 向下取整，非页对齐的小块 `[4113, 8013)` 会退化为**驱逐 0 页**；因此全文件驱逐必须用 `(0, 0)`，顺序滑动窗口必须按 `64 KiB`（兼容 4K/16K/64K 页大小）对齐。 |
| **H3** | **`Wave10CStoragePoolAndFenceTest` 堆外池追踪器契约** | `Wave10CStoragePoolAndFenceTest.java:42-64`<br>`AllocationTracker.java:15-28`<br>`DirectBufferPool.java:37-68` | `AllocationTracker.recordReuse()` 不加回 `liveBytes`，`Wave10C:63` 硬断言 `tracker.snapshot().liveBytes() == cachedBlocks * 4096L`。因此 `SSTableReader.readBlockBuffer()` 的 `pread` 临时读取缓冲**严禁借用 `BlockCache` 所属的 `MemoryPool`**；保持 `ByteBuffer.allocate(length)`（叠加 `-Djdk.nio.maxCachedBufferSize=262144` 约束 JDK 载体线程临时直缓上限）零泄漏、零 UAF 且与 `DiskIterator`/子类 100% 兼容。 |
| **H4** | **既有 `ColdLiveCountTest` 与 `IORecoveryTest` 契约** | `ColdLiveCountTest.java:115-127`<br>`IORecoveryTest.java:43-48`<br>`TieringConfigTest.java:24-39`<br>`Wave11DObservabilityAndConfigTest.java:55-57` | ① `ColdLiveCountTest.重启后计数恢复:124-125` 在 `new ColdStorageEngine(config)` 后未调 `refreshLiveCount()` 即断言精确去重值 `4`（与懒加载“启动 0 数据块读取”直接冲突，须显式授权更新，见第 6 节）；② `IORecoveryTest:43,48` 显式传 `useMmap=true` 并断言 `mappedBytes() > 0`，须在 `useMmap=true` 时保持 `setMappedBytes(totalSize)`、`pread` 模式上报 `0`；③ `TieringConfigTest:34` 断言 `application.yaml` 中 `cache.block-size == 1024`，`Wave11DObservabilityAndConfigTest:57` 断言 `TieringConfig.load(null)` 中 `compactionRateLimitMbps == 0.0`，两者均可 100% 保持不动。 |
| **H5** | **`cloud-gate.sh` 中 `essd_1c1g_short_limit` 的真实运行条件** | `scripts/cloud-gate.sh:1556-1660` | `run_essd_1c1g_short_limit` 在 `1C1G`（`MemoryMax=1G / Swap=0 / CPUQuota=100%`）下使用 `gc_mode="zgc"`、`-Xms256m -Xmx512m`、`memory.limit=32MiB`、`block-size=2048`（未传 `--profile=compact` 与 `MALLOC_ARENA_MAX=2`），写入 `~380 MiB` 不可压缩冷数据并跑 5s 混合探针，门禁要求 **`oom=0`、`peak_rss < 750 MiB`、`p99 < 15 ms`、`ops >= 3000/s`、`err=0`**。这要求默认启动（即便未显式指定 `--profile=compact`）就启用 `pread` + `posix_fadvise` + 懒加载 + 无 1s 全扫 `refreshLiveCount`，以在不弱化 `cloud-gate.sh` 任何一行断言的前提下令 `9/9` 一次性转绿！ |

---

## 2. Non-goals（本次严禁触碰范围）

1. **条件项 Slab `MemTable` 严守决策门**：本阶段首轮施工**严禁**改造 `MemTable` 数据结构（保留现有 256 段 SkipList 实现）。仅在完成本 ADR 第 1~3 项并在云端 `1C1G`（`--profile=compact`）实测后，**若实测稳态/峰值 RSS 仍 `>= 550 MiB`**，才单开增补方案启动 Slab `MemTable`；若 `< 550 MiB` 则直接结项，严防过度设计。
2. **严禁破坏磁盘与线协议格式**：WAL v1/v2、SSTable Footer v1/v2、Blocked Bloom v1/v2、Block v1/v2（LZ4）、`Manifest` v1/v2、`checkpoint.bin` v1/v2、`TKCL v1`、`TKML v1/v2`、`TK\x00..TK\x08` 编码与 S3 PITR 归档保持 **100% 字节向后兼容**。
3. **严禁触碰热路径零缺陷核心与未接线集群原型**：不重构 `RespDecoder`/`RespEncodedBuf`/`DirectBufferPool` 4K 桶映射/`MvccStorageEngine`/`BoundedVirtualKeyExecutor`；不触碰 Batch 3 分布式范围（Multi-Raft / 2PC / `RegionManager` / `SplitController` / `MergeController` / `StreamingMigrator`）与 Stage 6 深度多级 Leveled / Blob-KV 分离（`LeveledCompaction` 保留兼容不做激进重构）。
4. **严禁引入重型第三方依赖或 JNI**：`tiering-storage/pom.xml` 保持纯 JDK 25 + `tiering-protocol`（零新 JAR、零 `.so`/`.dll`、零 `--add-opens`）。
5. **严禁弱化任何既有测试断言或 `cloud-gate.sh` 门禁阈值**，严禁在仓库代码/脚本/文档中写入任何服务器 IP、SSH 别名、主机名或凭据。

---

## 3. Invariants（不可破坏的系统不变量）

1. **WAL-Before-Apply 与 `ENOSPC` Fail-Closed（`ADR-0350`）**：冷盘 I/O 与自适应 Compaction 改造绝不削弱 WAL 先行与满盘拒绝语义；`WalFsyncLatencyWindow` 采样纯内存无锁（`~5 ns`），绝不抛异常或阻塞 `L5a`/`L5b`。
2. **7 层无环锁序严守**：`L1(backgroundTierLock) -> L1.5(demotionLock) -> L2(checkpointLock) -> L3(keyLock[0..255]) -> L4(ColdStorageEngine.rwStripes[0..15]) -> L5a(WALShard.ioLock) -> L5b(WALShard.shardLock)`。Compaction Phase 2 仍在 **零锁、零 `synchronized`** 下运行，限速休眠与 `posix_fadvise` 均在锁外执行；`BlockCache` 写锁仍按 `0..15` 升序加锁，严禁反向获取 `L4`。
3. **`P0-10` 零堆外 UAF 与零泄漏**：`BlockCache` 严禁使用 `StampedLock.tryOptimisticRead()`；所有 `memoryPool.release(node.buffer)` 严格位于全分条 `writeLock` 内；`usedBytes` 会计严格在 `writeLock` 内与 `index` 增删同步维护；`PosixFadviseNative` 的 FFM `Arena.ofConfined()` 全部 `try-with-resources` 确定性关闭，零堆外内存泄漏、零 FD 泄漏。
4. **懒加载下的零静默损坏（Fail-Stop）**：启动期仅读并校验 `Manifest` CRC32C、Footer CRC32C 与按需打开的 Index / BlockedBloom CRC32C；任何 Data Block 首次被冷读、`DiskIterator` 或 `CompactionTask` 读取时，**必须**经 `Block.verifyAndDecompress()` / `Block.decode()` 校验完整 Block v1/v2 CRC32C，位翻转必抛 `ColdCorruptionException`，零静默脏数据。
5. **虚拟线程零钉死（`jdk.VirtualThreadPinned = 0`）**：`AdaptiveCompactionRateLimiter` 与 `CompactionRateLimiter` 采用无锁 GCRA CAS + `LockSupport.parkNanos`（零 `synchronized`）；`FileChannel.read(dst, pos)` 无锁 `pread64` 不钉死虚拟线程；`PosixFadviseNative` 无 `synchronized`。
6. **冷热墓碑与并发清空一致性（`ADR-0402` / `ADR-0403`）**：墓碑占比合并若先刷 `pending`，严守 `L4` 写锁与时间单调序，Phase 3 严格校验 `!closed && !closing && clearEpoch == capturedClearEpoch && allInputsPresentLocked(inputs)`，失效必物理删残表（零孤儿 `.sst`、零复活已删键）。

---

## 4. Design Options & Trade-offs（5 个核心架构权衡项，待 Tech Lead 拍板）

> **推荐组合：`1 / 1 / 1 / 1 / 1`**

### 权衡 1：默认冷盘 I/O 模式（`pread` vs `mmap`）与 `posix_fadvise(DONTNEED)` 生效范围

| 选项 | 方案概要 | 复杂度 | 风险 | 内存 / 性能收益与兼容 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | 全局默认 `--cold-io-mode=pread`（保留 `--cold-io-mode=mmap` 一键回退）；`storage.cold-fadvise` 支持 `write_scan \| always \| off`：**标准模式默认 `write_scan`**（`SSTableWriter.finish()` `force(true)` 后全文件 `DONTNEED` + `CompactionTask` 输入关闭 `DONTNEED` + `DiskIterator` 每 `4 MiB` 按 `64 KiB` 对齐滑窗 `DONTNEED`），消除写/合并/扫描页缓存膨胀且允许空闲 cgroup RAM 充当零成本二级读缓存；**`--profile=compact` 默认 `always`**（额外对每张表每累积 `4 MiB` 随机 `pread` miss 触发全文件 `DONTNEED`，彻底杜绝 `1C1G` 承载多 GiB 冷数据时的双缓存与 cgroup 颠簸） | 中 | 低 | `BlockCache` 命中热路径（`SA_COLD_GET_ZIPF 3.44M ops/s`）**0 影响**；`VmRSS` 彻底剔除 `.sst` `RssFile`；未修改 `cloud-gate.sh` 的 `essd_1c1g_short_limit` 亦可直接消除 `380 MiB` 写入页缓存膨胀转绿；HDD/大内存节点点读保留 OS 二级缓存不掉速 |
| **选项 2** | 全局默认 `pread` + `cold-fadvise=always`（连非 compact 模式也对每次随机 miss 定期驱逐页缓存） | 中 | 低中 | 内存最严苛，但大内存（`4C8G` / HDD）随机读超出 `BlockCache` 时放弃了免费 OS 页缓存，可能抬高 HDD 随机读尾延迟 |
| **选项 3** | 默认继续保持 `mmap`，仅在 `--profile=compact` 开启 `pread` | 低 | 中 | 默认 `java -jar` 与现有 `cloud-gate.sh`（不传 `--profile=compact`）仍会撞上 `mmap` RSS 悬崖 |

### 权衡 2：懒加载启动与消除两颗全冷盘扫描炸弹（`refreshLiveCount` + `rehydrateFromStorage`）

| 选项 | 方案概要 | 复杂度 | 风险 | 启动 RTO / 运行期开销与测试影响 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | **全路径统一懒加载**：① `ColdStorageEngine` 构造不再调用 `refreshLiveCount()`，改为 `O(tables)` 汇总 `SSTableMeta.entryCount()` 作为初始 `liveCountCache`（`liveCountKnown=true, liveCountStale=!tables.isEmpty()`），零 Data Block 读取；后台 `cold-live-count-refresher` 当冷盘体积 `> 4 MiB` 时**禁止 1s 周期全扫 `.sst`**，改用 `O(tables)` 元数据估算并在每次全量 Compaction 结束时零成本刷新精确活键数（保留显式 `refreshLiveCount()` API 供测试与诊断）；② `Main.java:221` 仅扫描热层 `MemTable` 回填向量索引，仅当存在向量迹象（`vectorStore.size() > 0 \|\| 存在 .vidx/.tvif \|\| 存在 cold/.has-vectors 标记 \|\| 热层发现向量`）才全扫冷层（`VectorIndexSyncStorageEngine` 首次写 `VECTOR` 时原子落盘 0 字节 `.has-vectors` 标记，保留 `--vector-rehydrate-cold=auto\|always\|never` 开关） | 中 | 低 | `817 MiB` 冷启动 RTO 从 **`9.36s` 压至 `< 1.5s`**，空载启动 RSS 从 `1,738 MiB` 压至 JVM 底噪；彻底消灭 `1C1G` 上每秒全扫 `380 MiB` 的 CPU/IO 黑洞；**仅需显式授权更新 1 处旧单测** `ColdLiveCountTest.重启后计数恢复:123-126` |
| **选项 2** | 仅在 `Main` 开启 `lazyStartup=true`，`new ColdStorageEngine(Config)` 默认仍同步全扫 | 低 | 中 | `ColdLiveCountTest` 0 改动，但 `PitrRecoveryCoordinator` 与嵌入式调用方在多 GiB 冷盘下仍暗藏重启 OOM 陷阱，生产与单测行为分裂 |
| **选项 3** | 保留启动与 1s 全扫，仅替换 `mmap → pread` | 极低 | 高 | 无法解决 `9.36s` 启动 RTO，且 `1C1G` 上 1s 全扫 `pread` 仍会持续打爆单核 CPU 与 ESSD 带宽（**不可取**） |

### 权衡 3：`AdaptiveCompactionRateLimiter` 默认策略与 `compaction-rate-limit-mbps` 兼容性

| 选项 | 方案概要 | 复杂度 | 风险 | 吞吐 / 尾延迟与兼容性 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | 新增一等配置 `storage.compaction-rate-mode: adaptive \| static \| off`（CLI `--compaction-rate-mode`），在 `Main` / `config/application.yaml` / `--profile=compact` 下**默认 `adaptive`**（`low=3 / high=6 / critical=10`，`min=8 / base=20 / max=128 MB/s` [compact `max=64`]，`walFsyncP99BrakeMs=25.0`，无锁 GCRA CAS + `parkNanos`）；当用户显式设置 `compaction-rate-limit-mbps > 0` 且未指定 `mode` 时**自动按 `static` 兼容**（100% 保护 `ADR-0402` / `Wave11D` / `vps-soak-test.sh` 显式限速契约）；`ColdStorageEngine.Config.defaults(dir)` 保持无参默认 `0.0 / off`（零破坏 `Wave11D:319-325` 与 `Wave11DObservabilityAndConfigTest:57`） | 中 | 低 | 生产开箱消除 500k 压测 `51.18%` 休眠与 `300 ms` 写停顿，同时在 HDD 上凭 `walFsyncP99 > 25 ms` 自动折半刹车保前台延迟；**存量单测 0 改动** |
| **选项 2** | 连 `ColdStorageEngine.Config.defaults(dir)` 也默认开启 `adaptive` | 中 | 低 | 需显式授权更新 `Wave11D:320,324`（原本断言 `defaults()` 下 `throttledNanos == 0`） |
| **选项 3** | `compaction-rate-mode` 默认 `off`，仅在 `--profile=compact` 启用 | 低 | 中 | 常规 `4C8G` 节点默认仍无自适应保护 |

### 权衡 4：有界 `BlockCache` 字节预算与容器/启动脚本默认 Profile（`--profile=compact`）

| 选项 | 方案概要 | 复杂度 | 风险 | `1C1G` 收益与部署体验 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | `CachePolicy` 扩展 `maxBytes`（保留 1 参构造 100% 兼容）；新增 `cache.block-cache-max-bytes`（CLI `--block-cache-mb`，标准 `pread` 默认 `64 MiB`、`--profile=compact` 默认 `32 MiB`，按 `max(blockSize, maxBytes / 4096)` 缩放条目上限，大值超分片预算直接跳过防洗池）；新增统一启动脚本 `scripts/tiering-kv.sh` 支持 `--profile=compact\|performance`；`deploy/Dockerfile`、Helm 与 `vps-soak-test.sh` **默认注入 `MALLOC_ARENA_MAX=2`**，且 `Dockerfile` 默认 `TIERING_PROFILE=compact`（未覆盖 `JAVA_OPTS` 时自动套用 Report 07 实测最优的 **G1GC 紧凑参数** `-XX:+UseG1GC -Xms128m -Xmx512m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 -Djdk.nio.maxCachedBufferSize=262144`） | 中 | 低 | `docker run --cpus=1 --memory=1g` 开箱即落入 `~350–450 MiB` 稳态 RSS（远低于 `550 MiB` 门控线与 `750 MiB` 门禁）；不破坏 `TieringConfigTest:34`（`application.yaml` 保留 `block-size: 1024`）及 Helm 既有 `javaOpts` 覆写 |
| **选项 2** | `deploy/Dockerfile` 继续默认 ZGC `-Xmx1g`，用户须手动设 `TIERING_PROFILE=compact` 才切 G1GC | 低 | 低 | 大堆默认体验不变，但小规格容器默认开箱 RSS 仍偏高（`~600+ MiB`），偏离产品定位 |

### 权衡 5：墓碑占比回收的元数据持久化方式（内存精确计数 vs `Manifest v3`）

| 选项 | 方案概要 | 复杂度 | 风险 | 回收效果与磁盘格式兼容 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | `SSTableWriter` 写入时零成本精确统计 `tombstoneCount`；`ColdStorageEngine` 在内存中维护 `Map<Long, Long> tableTombstoneCounts` 与 `pendingTombstoneCount`，**`Manifest v2` / `Footer v2` 零字节改动**；当 `totalTombstones >= 1,000`（可配）且 `totalTombstones / totalEntries >= 0.25`（可配）时自动触发墓碑回收（含 `pending` 满阈自动先刷盘再合并，及允许单表内高墓碑占比合并），单飞门控杜绝批量删除期间合并风暴 | 低中 | 极低 | **100% 零格式变更、零升/降级风险**；彻底根治 Report 10「90% 删除后 `50.7 MiB` 滞留」；启动恢复经 `ColdTombstoneReconciler` 补写的 `pending` 墓碑亦实时计入 |
| **选项 2** | 升级 `Manifest v3` 为每张 `SSTableMeta` 持久化 8 字节 `tombstoneCount` | 中 | 中 | 重启后仍记得历史表内墓碑数，但引入新磁盘版本、须补全 v1/v2/v3 跨版本黄金文件与回退迁移流程 |

---

## 5. Detailed Design（详细设计与并发/失败模型）

> 本节按推荐组合 **`1 / 1 / 1 / 1 / 1`** 详述（零磁盘格式变更、零新第三方依赖、零 `--add-opens`）。

### 5.1 冷盘 `pread` + Java 25 FFM `PosixFadviseNative`（跨平台安全降级）

#### 1) 冷盘 I/O 与 `fadvise` 配置（`ColdIoOptions`）
在 `tiering-storage` 新增 `io.tieringkv.storage.cold.ColdIoOptions`（对齐 `SstableFormatOptions` / `CompactionRateLimitOptions`）：
- `enum ColdIoMode { PREAD, MMAP }`：
  - 优先级：`显式编程构造 > CLI --cold-io-mode > JVM -Dtieringkv.storage.cold-io-mode > ENV TIERING_COLD_IO_MODE > YAML storage.cold-io-mode > Profile > 默认 pread`；
  - 非法值严格 **Fail-Closed** 抛 `IllegalArgumentException`。
- `enum ColdFadviseMode { OFF, WRITE_SCAN, ALWAYS }`：
  - 优先级：`显式编程构造 > CLI --cold-fadvise > JVM -Dtieringkv.storage.cold-fadvise > ENV TIERING_COLD_FADVISE > YAML storage.cold-fadvise > Profile (compact=always, standard=write_scan)`；
  - `MMAP` 模式下忽略点读 `fadvise`，写/合并仍可按模式提示。

#### 2) 纯 Java 25 FFM `PosixFadviseNative`（`io.tieringkv.storage.io.PosixFadviseNative`）
严格复刻 `IoUringNative.java` 已在远端 CI 双架构（`linux/amd64`, `linux/aarch64`）验证通过的 FFM 绑定模式：
- **符号与 ABI（零反射、零 `--add-opens`、零 JNI）**：
  - 门控检查：`isLinuxOs(osName)` 且 `arch ∈ {amd64/x86_64, aarch64/arm64}`；
  - 通过 `Linker.nativeLinker().defaultLookup()` 绑定标准 libc 三个符号：
    1. `open(const char *path, int flags, ...)` → `FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT)` 配合 **`Linker.Option.firstVariadicArg(2)`** 传 3 参 `open(path, O_RDONLY | O_CLOEXEC, 0)`，确保 `linux/amd64` 与 `linux/aarch64` 严守 C 变参 ABI（红线 2）；当并发 Compaction 删表导致 `open()` 返回 `-1` 且 `errno == ENOENT (2)` 时静默返回 `false`，不打印 `WARN` 日志、不递增 `adviseErrorsTotal`；
    2. `posix_fadvise(int fd, off_t offset, off_t len, int advice)` → `FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT)`（`POSIX_FADV_DONTNEED = 4`，`POSIX_FADV_SEQUENTIAL = 2`，Linux 64 位 `amd64`/`aarch64` 完全一致）；
    3. `close(int fd)` → `FunctionDescriptor.of(JAVA_INT, JAVA_INT)`。
  - **跨平台 / 无权限 / seccomp 安全降级矩阵**：
    - Windows / macOS → `active = false, fallbackReason = "non_linux_os"`（零 FFM 调用，静默 no-op）；
    - 非 `amd64`/`aarch64` → `active = false, fallbackReason = "unsupported_arch"`；
    - 未传 `--enable-native-access` 抛出 `IllegalCallerException` → 捕获降级 `active = false, fallbackReason = "native_access_denied"`，输出单次 `WARN` 日志，**绝不阻断启动或读写**；
    - libc 符号缺失（`UnsatisfiedLinkError`）或容器 seccomp 返回 `EPERM`/`ENOSYS` → 安全降级并计数，**永不抛异常影响数据路径**。
- **页对齐与调用时机（规避 Linux `mm/fadvise.c` 零驱逐陷阱）**：
  - **写盘完成（`SSTableWriter.finish():174`）**：在 `rawOut.getChannel().force(true)` **之后**（确保全部页已变干净！），调用 `PosixFadviseNative.adviseDontNeedFile(path)`（`offset = 0, len = 0` 驱逐全文件）；
  - **顺序扫描与 Compaction（`DiskIterator` & `CompactionTask`）**：
    - `DiskIterator` 维护 `long lastAdvisedEnd = 0L`，每顺序推进 `>= 4 MiB` 时计算 `long alignedEnd = currentOffset & ~65535L`（`64 KiB` 对齐，兼容 `4K`/`16K`/`64K` 页大小），调用 `adviseDontNeedRange(path, lastAdvisedEnd, alignedEnd - lastAdvisedEnd)` 并推进游标；关闭时（`CompactionTask.run()` `finally`）对全部输入表执行 `adviseDontNeedFile(inputPath)`；
  - **随机 `pread` 点读（`SSTableReader.readBlockBuffer()`，仅 `ColdFadviseMode.ALWAYS` 启用）**：
    - `SSTableReader` 持有无锁 `AtomicLong bytesReadSinceAdvise`；每累积 `>= 4 MiB` 的 `BlockCache` miss 读取（约 1,000 个 4 KiB 块），以单飞 CAS 触发一次 `adviseDontNeedFile(path)`（`offset=0, len=0`）：既避免每块 syscall 开销（`< 0.002%` CPU），又彻底免疫非对齐页边界漏驱逐，且把单张冷表的 OS 页缓存驻留死锁在 `<= 4 MiB`；
  - **可观测指标**：`PosixFadviseNative` 暴露 `isActive()`、`fallbackReason()`、`LongAdder adviseCallsTotal`、`LongAdder adviseBytesTotal`、`LongAdder adviseErrorsTotal`，并透出至 `/metrics`（`tieringkv_cold_io_mode`、`tieringkv_cold_fadvise_active`、`tieringkv_cold_fadvise_calls_total`）与 `INFO tiering`。

#### 3) `SSTableReader` 无状态并发 `pread`
- `SSTableReader.readBlockBuffer()`（`SSTableReader.java:130-132,172-183`）继续基于 `FileChannel.read(dst, pos)`（JDK Linux `FileChannelImpl` 底层直调无锁 `pread64`，多线程与虚拟线程零 `positionLock` 竞争、零 `VirtualThreadPinned`）；
- `SSTableReader.open()` 仅读取尾部 45B Footer（验 CRC32C 与区间边界）+ Index + BlockedBloom（验 CRC32C），**零 Data Block 预读**；
- **为守住 H3（`Wave10CStoragePoolAndFenceTest:63`）并消除热路径每块 `byte[]` 垃圾分配**：`SSTableReader.readBlockBuffer()` 对平台工作线程（显式跳过虚拟线程以防每线程内存膨胀）且 `<= 64 KiB` 的常规冷块复用线程本地 `ThreadLocal<byte[]> READ_SCRATCH`（不触碰 `BlockCache` 的 `MemoryPool.AllocationTracker`），超大块回退独立堆分配；同时 `ChecksumValidator.crc32c(ByteBuffer, offset, length)` 增加 `hasArray()` 零切片直算快路径，并在紧凑 JVM 参数注入 `-Djdk.nio.maxCachedBufferSize=262144`。
- **生产实测补充优化（`d736f0a9`）**：
  1. **Size-Tiered Universal Compaction（STCS）**：`ColdStorageEngine.prepareCompactionPlan(IF_NEEDED)` 在非墓碑触发场景下按尺寸分层合并较新 L0 批次（当更老 L1 底表 `>= 2×` 当前 L0 批次平均大小时停止向上吞并并置 `dropTombstones = false` 防止旧键复活），彻底消除 `O(N^2)` 重写大底表与 1C CPU 争抢；墓碑触发或同层尺寸均衡时仍执行全量合并（`dropTombstones = true`）；
  2. **1C 前台冷读避让与异步 WAL 误刹车修复**：`TieringController` 仅对同步阻塞前台的 `FsyncPolicy.ALWAYS` 保持全权重 `25ms/50ms` 刹车，`EVERY_SEC`/`NO` 仅在 `> 1,000 ms` 极端盘卡顿时降速；`1C` 容器下空闲读允许最高 `64 MB/s` 消化 L0 积压，前台冷读活跃（`IOStatistics.readCount()` 增量 `>= 8`）且未触及 `critical` 水位时 `200 ms` 内自动退让至 `2 MB/s`；
  3. **扫描感知 `BlockCache` 抽样准入 & `WRITE_SCAN` 局部性**：当滑窗命中率 `< 15%` 时对非热点扫描未命中块按 `cacheKey.hashCode()` 稳定抽样 `1/8` 入池，其余 `7/8` 直接单遍验签查值并绕过写锁/驱逐抖动；`WRITE_SCAN` 模式下对已退役输入表与 `DiskIterator` 全扫立即执行 `DONTNEED`，而刚落盘活跃工作集表保留内核可回收干净页缓存（`pread` 零 `VmRSS`），`--profile=compact`（`ALWAYS`）仍全量即时 `DONTNEED`。

---

### 5.2 懒加载启动与消除双全盘扫描炸弹

1. **消除炸弹 #1：`ColdStorageEngine` 构造与 `cold-live-count-refresher`（`ColdStorageEngine.java:328-339,505-551`）**：
   - 构造阶段：读取 `Manifest` → 同步 `tableSlots`（此时全部 `slot.reader == null`，**0 张 `.sst` 被打开、0 字节 Data Block 读取**）→ 孤儿清扫 → 按 `O(tables)` 计算初始计数 `long approx = loaded.stream().mapToLong(SSTableMeta::entryCount).sum()`，直接发布 `liveCountCache = approx; liveCountKnown = true; liveCountDirty = !loaded.isEmpty();`；
   - `ioStats.setMappedBytes(useMmap ? totalColdBytes : 0L)`（保留 `IORecoveryTest:48` 在 `useMmap=true` 下 `mappedBytes > 0`，`pread` 模式下准确报 `0`）；
   - 运行期 `cold-live-count-refresher`（`L529-551`）：新增静态/可配门槛 `EXACT_LIVE_COUNT_MAX_DISK_BYTES = 4L << 20`（`4 MiB`）：
     - 若当前冷盘总字节 `<= 4 MiB`（小型测试或极小冷层），继续平滑执行精确扫描；
     - 若 `> 4 MiB`（真实生产冷层），**严禁每秒全盘解码 `.sst`**，改为 `O(tables)` 估算 `Math.max(0L, sum(meta.entryCount()) + pendingLiveCount - totalTombstones)` 并置 `liveCountDirty = false`；同时在每次全量 Compaction（`dropTombstones == true`）安装输出表后，利用 `output.entryCount()`（精确无重活键数）零成本校准 `liveCountCache`！
   - 显式调用 `cold.refreshLiveCount()` 仍保持同步精确遍历行为（100% 兼容所有显式调用单测），且内部遍历经 `DiskIterator` 自动带 4 MiB 滑窗 `fadvise(DONTNEED)`。
   - **顺带加固 `TieringReadStorageEngine.size()`（`L325-346`）**：当 `cold.hasColdData()` 且冷盘体积 `> 4 MiB` 时直接返回 `hotSize + cold.liveCount()`，杜绝 `INFO` / `DBSIZE` 在冷键数 `< 100,000` 但单值 `64 KiB`（冷盘 `300 MiB`）时触发全冷盘扫描！

2. **消除炸弹 #2：`Main.java:221` `VectorIndexSyncStorageEngine.rehydrateFromStorage()`**：
   - `VectorIndexSyncStorageEngine` 新增可选持久化标记路径 `Path coldVectorMarker`（默认 `<coldDir>/.has-vectors`，0 字节标记文件）+ 内存 `AtomicBoolean vectorMarkerWritten`：首次执行 `indexIfVector()`（写入合法 `VECTOR` 值时）原子创建标记文件（仅执行一次，非向量热路径 0 开销）；
   - 新增方法 `rehydrateFromHotOnly(StorageEngine hotEngine)`（只扫描内存 `MemTable`，微秒级，100% 覆盖 WAL 恢复出的热层向量）；原有 `rehydrateFromStorage()` 签名与全量扫描语义 **100% 保持不变**（零影响 `TieringConfigTest:173`、`Batch1*Test`）；
   - `Main.java:221` 按 `--vector-rehydrate-cold=auto|always|never`（默认 `auto`）决策：
     - 若 `always` 或存在向量迹象（`vectorStore.size() > 0 || vectorCheckpointFileExisted || coldVectorMarkerExists || skipStaleVectorSnapshot && vectorDirHasFiles`）→ 调用原有 `syncStorage.rehydrateFromStorage()`；
     - 否则（普通纯 KV / 多模型非向量实例）→ 仅调用 `syncStorage.rehydrateFromHotOnly(storage)`（0 冷块读取！）。若热层意外扫出向量则补充执行一次冷层扫描兜底，零漏索引可能。

---

### 5.3 有界 `BlockCache`（字节 + 条目双上限，守住 `P0-10` 与 4K 桶）

1. **`CachePolicy.java`**：
   - 扩展为 `public record CachePolicy(int capacity, long maxBytes)`，保留 1 参构造 `public CachePolicy(int capacity) { this(capacity, 0L); }`（`maxBytes <= 0` 表示仅按块数限容，100% 兼容全部存量单测）；
   - 新增 `CachePolicy.ofBytes(long maxBytes)`（自动按 `Math.max(64, (int) Math.min(Integer.MAX_VALUE, maxBytes / 4096L))` 计算条目上限）。
2. **`BlockCache.java`（`S3FifoShard`）**：
   - 分片初始化 `long shardMaxBytes = totalMaxBytes <= 0 ? 0L : Math.max(4096L, totalMaxBytes / shardCount)`；
   - 新增 `private long usedBytes;`（严格受 `lockAllWriteStripes()` 保护）与 `private final AtomicLong usedBytesGauge = new AtomicLong();`（`O(1)` 无锁观测）；
   - `put(CacheKey key, ByteBuffer data)`（在 `lockAllWriteStripes()` 内）：
     - 计算待分配堆外池实际容量 `int entryBytes = DirectBufferPool.alignedSize(data.remaining())`（精准对齐实际占用的 4K/8K/16K/64K/256K 桶字节数！）；
     - **防巨型块洗池护栏**：若 `shardMaxBytes > 0 && entryBytes > shardMaxBytes`（单个巨值超整分片预算），直接 `return` 跳过入池（不驱逐任何热块，请求仍由 `pread` 正常返回）；
     - 驱逐循环升级为：`while (index.size() >= capacity || (shardMaxBytes > 0 && usedBytes + entryBytes > shardMaxBytes)) { if (!evictOne()) break; }`；
     - 插入成功时 `usedBytes += copy.capacity(); usedBytesGauge.set(usedBytes);`；`evictNode` / `invalidate` / `clear` 释放 `node.buffer` 时同步扣减 `usedBytes` 并归零校验。
   - 暴露 `BlockCache.usedBytes()`、`BlockCache.maxBytes()`，接入 `/metrics`（`tieringkv_block_cache_used_bytes`、`tieringkv_block_cache_max_bytes`）与 `INFO tiering`。

---

### 5.4 早期 L0 Compaction、墓碑回收、`AdaptiveCompactionRateLimiter` 与 `Wave11D` 防抖根治

#### 1) 早期 L0 触发（`sst >= 4`）与墓碑占比回收
- `ColdStorageEngine.DEFAULT_COMPACTION_THRESHOLD` 从 `8` 降至 **`4`**（可配置 `storage.compaction-threshold`，范围 `[2, 1024]`）；
- `SSTableWriter` 新增 `private long tombstoneCount;`（`writeEntry()` 遇 `entry.deleted()` 递增）与 `public long tombstoneCount()`；
- `ColdStorageEngine` 新增：
  - `private long pendingTombstoneCount;`（随 `pending.put`/`clear` 精确增减，零遍历）；
  - `private final Map<Long, Long> tableTombstoneCounts = new HashMap<>();`（在 `L4` 写锁内随 `writeTable` / `flushPendingLocked` / `installCompaction` / `clearToEpochLocked` 同步更新；全量合并 `dropTombstones=true` 产出表墓碑数必为 `0`）；
  - 配置项：`tombstoneCompactionRatio`（默认 `0.25`，`0` 禁用）、`tombstoneCompactionMinCount`（默认 `1_000`）；
  - **双路径触发**：
    1. `put()` / `delete()` / `writeTable()` / `flushPending()` 持有 `L4` 写锁时判断 `shouldCompact = tables.size() >= config.compactionThreshold() || needsTombstoneCompactionLocked()`；
    2. `needsTombstoneCompactionLocked()`：当 `!tables.isEmpty()` 且 `totalTombstones = tableTombstones + pendingTombstoneCount >= minCount` 且 `totalTombstones / (double) (tableEntries + pending.size()) >= ratio` 返回 `true`；
    3. **单飞防风暴**：在 `put()` 路径若因墓碑占比需要刷 `pending`，仅当 `!compacting.get()` 时才执行 `flushPendingLocked(false)`，否则让后续删除继续在内存 `pending` 中合并，待当前 Compaction 完成进入 Phase 3 时由 `needRetrigger` 自动收口（批量删除 90% 仅触发 `1–2` 次合并，零写放大风暴）；
    4. `prepareCompactionPlan(IF_NEEDED)`：若满足 `needsTombstoneCompactionLocked()`，先在 Phase 1 写锁内将非空 `pending` 落盘（若有 `pendingTombstoneCount > 0`），并**放行 `tables.size() >= 1`**（彻底解决单个 `50.7 MiB` 表滞留问题！）。

#### 2) 滑动窗口 `WalFsyncLatencyWindow` 与 `AdaptiveCompactionRateLimiter`
- **锁外滑动窗口 `WalFsyncLatencyWindow`（`tiering-storage/.../wal/WalFsyncLatencyWindow.java`）**：
  - 固定 `128` 槽位双数组 `long[] timestampsNanos` + `long[] durationsNanos`（各 1 KiB，总占 `2 KiB`），通过 `AtomicInteger cursor` + `VarHandle.setRelease`/`getAcquire` 写入；
  - `WALWriter.forceSegment()`（`L176-180`）与 `appendAtomicDsync()`（`L148-154`）完成 `fsync` 后调用 `window.record(elapsedNanos)`（`~5 ns`、0 分配、0 锁、0 `VirtualThreadPinned`）；
  - `WALManager.recentFsyncP99Nanos()` 读取最近 `5s` 窗口内有效样本（`<= 128` 个）排序返回 P99（`0` 样本返回 `0L`），暴露至 `/metrics`（`tieringkv_wal_fsync_p99_ms`）与 `INFO persistence`。
- **无锁 GCRA `CompactionRateLimiter` 与 `AdaptiveCompactionRateLimiter`**：
  - 将 `CompactionRateLimiter` 内部令牌记账从 `ReentrantLock` 升级为 **纯无锁 GCRA `AtomicLong nextFreeNanos` CAS + `LockSupport.parkNanos`**（支持 `updateRateBytesPerSec(long newBps)` 动态无锁调速，当速率大幅上调时主动 `unpark` 活跃等待线程加速响应；且每经过一次 `MAX_PARK_SLICE_NANOS`（`50 ms`）即增量刷新 `throttledNanos` 并维护 `AtomicInteger activeWaiters`，彻底消除观察滞后）；
  - 新增 `AdaptiveCompactionRateLimiter`（持有无锁 `CompactionRateLimiter` 或继承其限速契约，由 `TieringController` 注入 `IntSupplier sstableCountSupplier` 与 `LongSupplier walFsyncP99NanosSupplier`）：
    - 水位常量（支持配置覆写）：`LOW = 3`、`HIGH = 6`、`CRITICAL = 10`；
    - 速率边界：默认 `minMbps = 8.0`、`baseMbps = 20.0`、`maxMbps = 128.0`（`--profile=compact`：`maxMbps = 64.0`、`baseMbps = 16.0`）；
    - 调速周期：`adjustIntervalNanos = 500 ms`（在 `acquire()` 切片入口通过 `AtomicLong lastAdjustNanos` CAS 触发，**无需额外后台线程**，零空闲资源占用！）：
      - **前台刹车优先（MD — Multiplicative Decrease）**：
        - 读取 `double fsyncP99Ms = walFsyncP99NanosSupplier.getAsLong() / 1_000_000.0`；
        - 若 `fsyncP99Ms > 2.0 * brakeThresholdMs`（默认 `> 50 ms`）：立即折半 `next = max(minMbps, cur * 0.5)`；
        - 若 `fsyncP99Ms > brakeThresholdMs`（默认 `> 25 ms`）：温和刹车 `next = max(minMbps, cur * 0.75)`；
      - **积压爬坡（AI — Additive Increase + 迟滞回落）**（仅当 `fsyncP99Ms <= brakeThresholdMs`）：
        - `sst >= CRITICAL (10)`：应急提速 `next = min(maxMbps, max(cur * 1.5, cur + 16.0))`；
        - `sst >= HIGH (6)`：高水位加速 `next = min(maxMbps, cur + 8.0)`；
        - `sst > LOW (3)`：温和爬坡 `next = min(maxMbps, cur + 4.0)`；
        - `sst <= LOW (3)`：迟滞回落 `next = max(baseMbps, cur * 0.90)`（仅当水位回落到 `<= 3` 才缓慢降速，杜绝在 `4..6` 间震荡）；
    - 每次调速同步更新 `StorageMetrics.setCompactionRateLimitMbps(next)` 与 `tieringkv_compaction_adaptive_brakes_total` 计数，实现 Prometheus / Grafana 实时可视调速曲线！

#### 3) 根治 `Wave11DCompactionRateLimiterFalsificationTest` 既有中断时序抖动（4 处精准修复）
1. **`SSTableWriter.close()`（`SSTableWriter.java:187-195`）**：当 `!finished` 时**禁止调用 `out.close()`**（绕过 `BufferedOutputStream.flush()` 触发 `ThrottledOutputStream.write()`），直接 `rawOut.close()` 后 `Files.deleteIfExists(path)`；
2. **`DiskIterator.hasNext()`（`DiskIterator.java:37-39`）与 `CompactionTask.run()`（`L56-92`）**：区分 `ClosedByInterruptException`（中断取消）与真实磁盘损坏——若捕获 `ClosedByInterruptException` 或 `Thread.currentThread().isInterrupted()` 或 `cancelSignal.getAsBoolean()`，统一转化为 `CompactionCancelledException` 而非 `ColdCorruptionException`；
3. **`CompactionRateLimiter` 休眠可观测性（`L141-172`）**：在 `LockSupport.parkNanos` 每次 50ms 切片返回后增量汇报 `throttledNanos` 并暴露 `hasActiveWaiters()`，确保中断探针精准命中休眠态；
4. **`ColdStorageEngine.executeCompaction()`（`L941-958`）**：捕获 `CompactionCancelledException` 进入 `finally` 清理前暂存并清除当前线程中断状态，确保 Phase 3 写锁获取、Pin 释放与残表删除绝对不被陈旧中断位打断，退出前按需恢复中断标志。

---

### 5.5 `--profile=compact` 配置装配与条件项 Slab `MemTable` 决策门

#### 1) `Main.parseArgs()` 与 `RuntimeProfile`（`tiering-server`）
- 修复 `Main.parseArgs(String[] args)`（`Main.java:458-469`）：单步迭代支持 `--key=value` 与 `--key value` 双形态（对无值非法孤立 `--flag` Fail-Closed 抛 `IllegalArgumentException`）；
- 新增 `RuntimeProfile { STANDARD, COMPACT, PERFORMANCE }`（解析优先级：`CLI --profile > -Dtieringkv.profile > ENV TIERING_PROFILE > 默认 standard`）：

| 参数 | `standard`（默认） | `compact`（`--profile=compact`） | `performance` |
| :--- | :--- | :--- | :--- |
| `storage.cold-io-mode` | `pread` | `pread` | `pread`（可配 `mmap`） |
| `storage.cold-fadvise` | `write_scan` | **`always`** | `write_scan` |
| `storage.compaction-threshold` | `4` | `4` | `4` |
| `storage.compaction-rate-mode` | `adaptive` (`8/20/128`) | `adaptive` (`8/16/64`) | `adaptive` (`16/32/160`) |
| `storage.tombstone-compaction-ratio` | `0.25`（min `1000`） | `0.25`（min `1000`） | `0.25`（min `1000`） |
| `cache.block-cache-max-bytes` | `64 MiB` | **`32 MiB`** | `128 MiB` |
| `wal.shards` / `wal.max-segment-bytes` | `16` / `64 MiB` | **`4` / `16 MiB`** | `16` / `64 MiB` |
| `memory.limit`（仅 YAML 未显式指定时） | `1 GiB` | **`128 MiB`** | `1 GiB` |
| `worker.shard-count`（仅 YAML 未显式指定时） | `min(16, cpus)` | **`min(4, cpus)`** | `min(16, cpus)` |
| 推荐 OS / JVM 预设（脚本与容器注入） | `MALLOC_ARENA_MAX=2`<br>ZGC + `ZUncommitDelay=30` | **`MALLOC_ARENA_MAX=2`**<br>`-XX:+UseG1GC -Xms128m -Xmx512m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 -Djdk.nio.maxCachedBufferSize=262144` | `MALLOC_ARENA_MAX=2`<br>`-XX:+UseZGC -Xms512m -Xmx2g -XX:+ZUncommit -XX:ZUncommitDelay=30` |

- **覆写优先级红线**：`CLI 显式参数 > JVM -D > ENV > YAML 显式配置项 > --profile 预设 > 内置默认值`。

#### 2) 启动脚本与容器接线
- 新增 `scripts/tiering-kv.sh`：官方跨平台 POSIX 启动脚本，自动识别 `--profile=compact|standard|performance`、默认导出 `MALLOC_ARENA_MAX=2`、按 Profile 自动组装对应 JVM GC/堆参数并透传全部参数至 `io.tieringkv.Main`；
- 更新 `deploy/Dockerfile:38-41`：新增 `ENV MALLOC_ARENA_MAX="2"` 与 `ENV TIERING_PROFILE="compact"`；若用户未显式覆盖 `JAVA_OPTS`，ENTRYPOINT 按 `TIERING_PROFILE` 自动选择 G1GC 紧凑参数或 ZGC 性能参数，并透传 `--profile="$TIERING_PROFILE"`；
- 更新 `deploy/helm/tiering-kv/values.yaml` / `templates/tiering-kv-statefulset.yaml` / `templates/_helpers.tpl` 与 `scripts/vps-soak-test.sh`：注入 `MALLOC_ARENA_MAX=2` 并支持 `tieringKv.profile`（不破坏现有 `helm-kind-e2e.sh` / `helm-cluster-pitr-kind-e2e.sh` 的自定义 `javaOpts`）。

#### 3) 有条件 Slab `MemTable` 决策门（严格量化门控）
- 依据 Report 07 账本推演：
  - `A3_G1_COMPACT` 不可回收底噪已实测为 **`326 MiB`**（空载 `103 MiB`）；
  - 叠加 Stage 3 `pread` + `fadvise(always)` + `32 MiB` 有界 `BlockCache` 消除 `230 MiB` `.sst` `Pss_File` 后，预期 `1C1G` 稳态 RSS 落在 **`360–440 MiB`**（峰值 `< 480 MiB`），已显著低于 `550 MiB`；
- **硬门控实测裁决（2026-12-21，详见 [v7.3.0-stage3-report.md](../benchmark/v7.3.0-stage3-report.md)）**：
  - `essd_1c1g_cold_stress`（`1C1G` 207 MiB）：实测 RSS **`333.50 MiB`**（`-40.3%` vs `559 MiB` 基线）；
  - `1C1G --profile=compact`（207 MiB 数据集）：峰值 **`330.56 MiB`** / 稳态 **`321.55 MiB`**，`oom=0`、`P99=3.69 ms`；
  - `1C1G --profile=compact`（380 MiB 数据集，冷盘 `328.6 MiB`）：峰值 **`349.45 MiB`** / 稳态 **`292.65 MiB`**，`oom=0`、`P99=5.87 ms`；
  - **正式结论**：所有 `1C1G` 场景均远低于 `< 550 MiB` 门控线（余量 `> 200 MiB`），**正式决定不实施 Slab `MemTable`**，保持当前已验证零缺陷的 `MemTable` 实现。

---

## 6. Backward Compatibility & Existing Test Contract Audit（向后兼容性与需显式授权调整的既有测试清单）

### 6.1 全维度向后兼容论证
1. **磁盘格式 100% 兼容**：SSTable v1/v2、Footer v1/v2、Blocked Bloom v1/v2、Block v1/v2（LZ4）、Manifest v1/v2、WAL v1/v2、`checkpoint.bin` v1/v2、`TKCL v1`、`TKML v1/v2` 与 S3 PITR 归档**零字节变更**。`v7.2.x` 数据目录无需迁移直接用 `v7.3.0` 启动，且可随时无损降级回 `v7.2.x`。
2. **Java API 源码兼容**：`ColdStorageEngine.Config`、`ColdStorageEngine` 构造器、`CachePolicy`、`TieringConfig.Storage`、`TieringConfig.Cache`、`StorageMetrics.Snapshot` 全部保留既有重载构造并委托新默认值，不破坏全仓 30+ 处调用点与 `PackageBoundaryTest`。
3. **跨平台 FFM 安全降级**：Windows / macOS / 非 `amd64|aarch64` / 未授予 `--enable-native-access` / seccomp 禁止环境均 100% 自动降级为 no-op，零异常、零功能受损。

### 6.2 需 Tech Lead 显式授权调整的既有测试清单（严禁静默修改）

经全仓逐行检索，**仅有 1 处既有测试契约**因 Stage 3 的「启动零 Data Block 读取懒加载」目标而发生预期行为变化，其余全仓既有单测（含 `Wave11D`、`Wave10C`、`IORecoveryTest`、`TieringConfigTest`、`ColdStorageEngineTest`、`CompactionTest`）均 **0 修改全绿**：

| 既有测试文件与位置 | 现状断言 | 冲突根因 | 建议调整（须 Tech Lead 显式批准） |
| :--- | :--- | :--- | :--- |
| `tiering-storage/src/test/java/io/tieringkv/storage/cold/ColdLiveCountTest.java:115-127`（`重启后计数恢复`） | 重启 `new ColdStorageEngine(config)`（6 张表含 1 条覆盖墓碑）后**未调 `refreshLiveCount()`**，直接断言 `liveCountKnown() == true` 且 `liveCount() == 4` | `ColdStorageEngine` 构造移除同步全盘 `refreshLiveCount()`（根治 Report 05 `9.36s` RTO / `1,738 MiB` 启动 RSS），启动即时值为 `O(tables)` 元数据之和 `6`（`liveCountStale == true`），经 `refreshLiveCount()` 后收敛为精确值 `4` | 升级为更强断言：启动后先断言 `liveCountKnown() == true`、`liveCountStale() == true`、`liveCount() == 6`（验证启动 0 数据块读取），再调 `restarted.refreshLiveCount()` 并断言 `liveCount() == 4`（与同文件其余 8 个用例保持一致） |

> 注：`Wave11DCompactionRateLimiterFalsificationTest.java` **不修改、不弱化任何断言**，而是通过第 5.4 节 4 处生产根因修复彻底消除中断时序抖动，并做 50 轮连续压测验证 `0/50` 失败。

---

## 7. Kill Switch & Rollback Plan（全量一键开关与回退）

| 能力 | 完整覆写链（高 → 低） | 默认值 | 一键回退效果 |
| :--- | :--- | :---: | :--- |
| **冷盘 I/O 模式** | 构造 > `--cold-io-mode` > `-Dtieringkv.storage.cold-io-mode` > `TIERING_COLD_IO_MODE` > YAML `storage.cold-io-mode` > Profile | **`pread`** | 设为 `mmap` 秒级切回 `MmapSSTableReader` |
| **Linux FFM `posix_fadvise`** | 构造 > `--cold-fadvise` > `-Dtieringkv.storage.cold-fadvise` > `TIERING_COLD_FADVISE` > YAML `storage.cold-fadvise` > Profile | `write_scan`（compact: `always`） | 设为 `off` 零 FFM 系统调用 |
| **有界 `BlockCache` 字节上限** | 构造 > `--block-cache-mb` > `-Dtieringkv.cache.block-cache-max-bytes` > `TIERING_BLOCK_CACHE_MAX_BYTES` > YAML `cache.block-cache-max-bytes` > Profile | `64 MiB`（compact: `32 MiB`） | 设为 `0` 退回旧版纯条目数限容 |
| **早期 L0 Compaction 阈值** | 构造 > `--compaction-threshold` > `-Dtieringkv.storage.compaction-threshold` > `TIERING_COMPACTION_THRESHOLD` > YAML `storage.compaction-threshold` | **`4`** | 设为 `8` 退回旧版合并阈值 |
| **墓碑占比回收** | 构造 > `-Dtieringkv.storage.tombstone-compaction-ratio` > `TIERING_TOMBSTONE_COMPACTION_RATIO` > YAML `storage.tombstone-compaction-ratio` | **`0.25`**（min `1000`） | 设为 `0` 关闭墓碑占比触发 |
| **自适应 Compaction 限速** | 构造 > `--compaction-rate-mode` > `-Dtieringkv.storage.compaction-rate-mode` > `TIERING_COMPACTION_RATE_MODE` > YAML `storage.compaction-rate-mode` > Profile | **`adaptive`**（显式 `mbps > 0` 时兼容 `static`） | 设为 `static` 或 `off` 即刻回退 Wave 11D 固定限速或不限速 |
| **运行态 Profile** | `--profile` > `-Dtieringkv.profile` > `TIERING_PROFILE` | `standard`（Docker: `compact`） | 设为 `standard` 或 `performance` 退回大堆 ZGC 预设 |
| **冷层向量启动回填** | `--vector-rehydrate-cold` > `-Dtieringkv.vector.rehydrate-cold` > `TIERING_VECTOR_REHYDRATE_COLD` | **`auto`** | 设为 `always` 强制恢复启动全扫冷层向量 |

---

## 8. Falsification & Differential Test Plan（Red → Green 证伪与差分测试计划）

1. **冷盘 `pread` / FFM `posix_fadvise` / 懒加载 / 有界 `BlockCache` 证伪套件（`Stage3ColdIoAndBlockCacheFalsificationTest`）**：
   - **懒加载 RTO 与 0 Data Block 预读证伪**：写入多张总计数十 MiB 的 `.sst` 并重启打开 `ColdStorageEngine`，验证打开时 `readers` 为空（0 张 `.sst` 映射、0 数据块读取）、首次点查仅打开命中表并实时校验 Block CRC32C；
   - **Bit-Rot Fail-Stop 不退化证伪**：在懒加载 `pread` 模式下对 `.sst` 中间 1 字节位翻转，验证启动成功（因未读 Data Block），首次点查/扫描该损坏块**立即抛 `ColdCorruptionException`**（零静默脏数据）；
   - **FFM 跨平台安全降级证伪**：在 Linux（WSL2/CI）上验证 `PosixFadviseNative.isActive() == true`、`adviseCallsTotal > 0` 且对已删除路径返回安全忽略；用模拟 OS/Arch 参数单元测试验证 Windows/macOS/非 `amd64|aarch64` 与拒绝 native access 路径 100% 静默降级；
   - **有界 `BlockCache` 字节上限与 `P0-10` 证伪**：插入混合 `4 KiB` / `64 KiB` / `256 KiB` 块验证 `usedBytes <= maxBytes` 严格成立、超大单块（`> shardMaxBytes`）不洗池；64 线程高并发 `pread` + `BlockCache` 字节驱逐 + 并发 Compaction 验证 `0 UAF / 0 堆外泄漏`；
   - **向量懒回填安全证伪**：非向量实例重启跳过冷扫（0 冷块读）；写入 `VECTOR` 键落冷并模拟未落 `.vidx` 崩溃重启，验证 `.has-vectors` 标记触发冷层补全，向量 100% 恢复。
2. **早期 L0 + 墓碑占比回收 + `AdaptiveCompactionRateLimiter` 证伪套件（`Stage3AdaptiveCompactionFalsificationTest`）**：
   - **90% 删除空间回收证伪（复刻 Report 10）**：写入 `5,000 × 2 KiB`（`~10 MiB`）不可压缩数据并合并成单表（`sst=1`），随后删除 `90%`（`4,500` 条）键，验证无需再写 7 张表即自动触发墓碑合并，磁盘冷层体积从 `~10 MiB` 缩容至 **`< 2.5 MiB`**，剩余 `500` 活键 100% 完好、被删 `4,500` 键绝不复活；
   - **早期 L0 触发证伪**：默认配置写入第 4 张表即触发合并（`sst < 4`）；
   - **AIMD 水位爬坡 + 迟滞 + `walFsyncP99` 主动刹车证伪**：使用确定性注入的 `sstableCount` 与 `walFsyncP99` 探针，验证：
     - `sst = 4/6/10` + `fsyncP99 = 2 ms` → 速率逐周期平滑爬升至 `maxMbps`；
     - `sst` 回落 `6 → 4` 不立即骤降，回落至 `<= 3` 才迟滞回调；
     - 注入 `walFsyncP99 = 35 ms`（软刹车 `×0.75`）与 `60 ms`（强刹车 `×0.50`）→ 速率立即跌向 `minMbps` 保护前台，且 `tieringkv_compaction_adaptive_brakes_total` 递增；
     - 64 虚拟线程并发调用无锁 GCRA `acquire()` + `cancel()` → 毫秒级退出且 `VirtualThreadPinned = 0`；
   - **`Wave11D` 中断抖动零复发验证**：在 WSL2 下连续循环执行 `Wave11DCompactionRateLimiterFalsificationTest` **50 次**（含高并发中断与 `close()`），断言 **`50/50` 全部通过（`< 200 ms`、0 残表）**。
3. **差分属性测试（`Stage3ColdIoAndCompactionDifferentialTest`）**：
   - 对 200 键空间执行 `10,000` 步随机操作序列（`PUT` / `PUT+TTL` / `DELETE` / `GET` / `SCAN` / `FLUSH` / 周期重开重启 / 并发 `compactIfNeeded`），在 `pread + fadvise + early L0 + tombstone reclaim + adaptive limiter` 下与纯内存参考模型逐步逐键比对，断言 **0 偏差、0 复活、0 丢数**，并混读 v1 + v2 黄金 `.sst` 验证向前兼容。
4. **`--profile=compact` 与 CLI 解析测试（`Stage3CompactProfileConfigTest`）**：
   - 覆盖 `Main.parseArgs` 双形态（`--profile=compact` 与 `--profile compact`）、全部新选项 6 级覆写优先级、YAML 显式字段压过 Profile 预设、非法参数 Fail-Closed，以及 `/metrics` 与 `INFO tiering` 新增指标精确输出；`bash -n` 校验 `scripts/tiering-kv.sh`。

---

## 9. Quantified Go/No-Go Gate & Validation Commands（量化验收门禁）

| 验收维度 | 量化 Go/No-Go 门禁 |
| :--- | :--- |
| **1. WSL2 4 模块全量回归** | `mvn -B -pl tiering-protocol,tiering-storage,tiering-server,tiering-cluster -Dsurefire.excludedGroups=benchmark test spotbugs:check` **0 失败**、`SpotBugs High = 0`、`JaCoCo 4/4` 达标（`scripts/coverage-check.sh`）、`Wave11D` 50 轮连跑 `50/50`、0 新增第三方依赖 |
| **2. WSL2 3 轮交替 A/B & JFR（`wsl-ab-jfr-bench`）** | `A = develop @ e0a899b4` vs `B = Stage 3`：`SA_HOT_GET` / `SA_COLD_GET_ZIPF` 吞吐无实质回退（`>= 97%` 基线）、`jdk.VirtualThreadPinned (>= 20 ms) = 0`、`errors = 0`；模拟大冷盘冷启动 RTO 显著压缩（目标 `>= -70%`）与启动空载 RSS 大幅下降 |
| **3. 双云快速门禁（`stage3`）** | `./scripts/cloud-gate.sh --quick --stage=stage3` **9/9 全部 `PASS`**（重点：`essd_1c1g_short_limit` 转绿：`oom=0`、`peak_rss < 750 MiB`、`p99 < 15 ms`、`ops >= 3000/s`、`err=0`，**零修改其断言阈值**） |
| **4. 双云基准复测与 Slab 门控评估** | `./scripts/cloud-gate.sh --bench` 全量对照 `v7.2.1` 基线产出涨跌表（重点关注 `essd_1c1g_cold_stress` RSS 相对 `559 MiB` 显著下降、`essd_2c2g_90_10_scan` 与 `hdd_fsync_always_c50` 零回归）；额外实测 `1C1G + --profile=compact` 稳态/峰值 RSS，明确判定是否触发 `< 550 MiB`（免做 Slab `MemTable`）还是 `>= 550 MiB`（启动条件项） |
| **5. 远端 Linux CI** | `--no-ff` 合入 `develop` 后远端 Linux CI **26/26 全绿**（含 `jepsen-e2e`、`block-device-chaos`、`helm-cluster-pitr-kind-e2e`、`spotbugs-high`、`kernel-coverage-gate`、Trivy `0-CVE`） |

```bash
# 本地 WSL2 4 模块全量单测 + SpotBugs High + JaCoCo 4/4
mvn -B -N install
mvn -B -pl tiering-protocol,tiering-storage,tiering-server,tiering-cluster \
    -Dsurefire.excludedGroups=benchmark test spotbugs:check jacoco:report
bash scripts/coverage-check.sh

# 打包 shaded JAR 并跑双云 Stage 3 门禁（9/9 全绿）与基准复测
mvn -B -pl tiering-server -am -DskipTests -Dspotbugs.skip=true package
./scripts/cloud-gate.sh --quick --stage=stage3
./scripts/cloud-gate.sh --bench
```

---

## 10. Proposed Atomic Commit Plan（待 `GO` 后按此顺序切分支实施）

建议分支：`feat/v7.3.0-low-footprint-cold-io-and-adaptive-compaction`

1. **`feat(storage): add pread cold I/O, FFM posix_fadvise, lazy startup, and byte-bounded BlockCache`**
   - 新增 `ColdIoOptions`、`PosixFadviseNative`（Java 25 FFM Linux `amd64`/`aarch64` + 跨平台安全降级）；
   - `SSTableWriter.finish()`、`DiskIterator`、`CompactionTask`、`SSTableReader` 接入 `pread` 与页对齐 `posix_fadvise(DONTNEED)`；
   - `ColdStorageEngine` 懒加载启动（移除构造同步全扫、冷盘 `> 4 MiB` 禁用 1s 全扫 `cold-live-count-refresher`、`TieringReadStorageEngine.size()` 保护）与 `VectorIndexSyncStorageEngine` `.has-vectors` 懒回填；
   - `CachePolicy` + `BlockCache` 字节与条目双上限（含超大块绕过与观测指标）；
   - 同步更新获批的 `ColdLiveCountTest.重启后计数恢复:123-126`。
2. **`feat(storage): add early L0 & tombstone-ratio compaction, AdaptiveCompactionRateLimiter, and fix interrupt flake`**
   - 默认 `compactionThreshold` 调至 `4`；新增 `SSTableWriter.tombstoneCount()`、`ColdStorageEngine` 墓碑占比回收（含 `pending` 自动刷盘与单表合并、单飞防风暴）；
   - 新增无锁 `WalFsyncLatencyWindow` 接入 `WALWriter`/`WALManager` 暴露实时 `walFsyncP99`；
   - `CompactionRateLimiter` 升级无锁 GCRA CAS + `parkNanos`，新增 `AdaptiveCompactionRateLimiter`（`low=3/high=6/critical=10` + AIMD + `walFsyncP99` 刹车）并由 `TieringController` 接线；
   - 落地 4 处 `Wave11D` 中断时序抖动根治修复（`SSTableWriter.close`、`DiskIterator`/`CompactionTask` `ClosedByInterruptException`、增量 `throttledNanos`、中断状态清理）。
3. **`feat(server,ops): add --profile=compact, CLI =value parsing, metrics, and MALLOC_ARENA_MAX=2 defaults`**
   - 修复 `Main.parseArgs` 支持 `--key=value`，新增 `RuntimeProfile`（`standard|compact|performance`）及全量新配置（CLI / `-D` / ENV / YAML / Profile 优先级与 Fail-Closed 校验）；
   - `ManagementHttpServer` (`/metrics`) 与 `ServerInfoProvider` (`INFO tiering` / `persistence`) 暴露 `cold_io_mode`、`cold_fadvise_*`、`block_cache_used/max_bytes`、`wal_fsync_p99_ms`、`compaction_adaptive_brakes_total`；
   - 新增 `scripts/tiering-kv.sh`，更新 `deploy/Dockerfile`、Helm `values.yaml` / StatefulSet 与 `scripts/vps-soak-test.sh` 默认注入 `MALLOC_ARENA_MAX=2` 与紧凑 Profile 支持。
4. **`test(storage,server): add Stage 3 falsification, differential, and 50x Wave11D stability tests`**
   - 落地 `Stage3ColdIoAndBlockCacheFalsificationTest`、`Stage3AdaptiveCompactionFalsificationTest`、`Stage3ColdIoAndCompactionDifferentialTest` 与 `Stage3CompactProfileConfigTest`；完成 WSL2 全量单测、SpotBugs、JaCoCo 4/4 与 `Wave11D` 50 轮连跑验证。
5. **`docs(benchmark): archive Stage 3 A/B, JFR, cloud-gate 9/9, and 1C1G Slab gate decision`**
   - 完成 WSL2 3 轮交替 A/B + JFR、`./scripts/cloud-gate.sh --quick --stage=stage3` **9/9 全绿**、`./scripts/cloud-gate.sh --bench` 复测与 `1C1G` `--profile=compact` RSS 测量（给出 Slab `MemTable` `< 550 MiB` 门控结论），归档 `docs/benchmark/v7.3.0-stage3-report.md` 并更新 `ADR-0405` 状态为 `Accepted`。
