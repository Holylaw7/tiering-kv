# ADR-0397: Wave 10D — 64B Cache-Line Blocked Bloom、定长 45B Footer v2、Block v2（前缀差分 / 纯 Java LZ4 / Restart 二分）与 BlockCache 读写锁升级

- **状态**：Accepted（`v7.1.0` · Wave 10D · 主线 B 第二波，拍板选型 `1 / 2 / 1`）
- **前置**：[ADR-0018](ADR-0018-sstable-format.md)（SSTable v1 格式）、[ADR-0026](ADR-0026-sstable-io-strategy.md)（mmap 零拷贝块读）、[ADR-0028](ADR-0028-block-cache-strategy.md)（BlockCache）、[ADR-0376](ADR-0376-consistent-physical-snapshot.md)（真一致物理快照）、[ADR-0377](ADR-0377-wal-continuous-archive-and-pitr.md) / [ADR-0378](ADR-0378-s3-archive-pitr-cli-and-console.md)（S3 PITR）、[ADR-0396](ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md)（Wave 10C 堆外池 4× 降本与冷层围栏剪枝）

---

## 1. 背景与源码实勘基线（Context & Verified Baseline）

Wave 10C（`ADR-0396`）落地后，冷层 4 KiB 块已 100% 命中 `DirectBufferPool` 4K 桶（堆外内存 `-73.6%`，`COLD_POOL_FENCE` 达 `3.91M ops/s`），但基于当前主干 `06f8752b` 全模块只读实勘与历史真机 JFR 报告（[v6.3.0-kernel-optimization-report.md](../benchmark/v6.3.0-kernel-optimization-report.md)、[v7.0.1-jfr-optimization-report.md](../benchmark/v7.0.1-jfr-optimization-report.md)、[v7.1.0-wave10c-report.md](../benchmark/v7.1.0-wave10c-report.md)），冷层 SSTable 存储引擎仍存在 4 个结构性瓶颈：

| 瓶颈 | 源码位置 | 实勘根因与已测基线 |
| :--- | :--- | :--- |
| **1. 全局随机 Bloom 缓存行抖动与零校验** | `tiering-storage/.../storage/cold/filter/BloomFilter.java` | `mightContain()` 对整张 `long[]` 执行 `k=7` 次全局随机位探测（1M 键表 ≈ 1.25 MB 时每次探测跨 2–7 条随机 L2/L3/DRAM 缓存行）；采用逐字节 `FNV-1a`（每字节串行乘法依赖）；且 v1 Bloom 载荷无 CRC32C（静默位翻转可导致假阴性丢键）。基线（20K 键小表 L2 命中）：FPR `0.4150%`，`165.2 ns/probe`。 |
| **2. Footer v1 缺乏格式扩展位** | `tiering-storage/.../storage/cold/SSTableWriter.java` (`FOOTER_SIZE=45`)、`SSTableReader.java`、`MmapSSTableReader.java` | Footer 定长 `45 B`，但 `indexSize`（`8 B`）与 `bloomSize`（`8 B`）高 4 字节恒为 0（受 Java `byte[]` 最大长度 `< 2 GiB` 约束，实际读路径均强转 `(int)`）；版本硬编码 `== 1`，无法自描述 Bloom 类型、Block 版本或压缩算法。 |
| **3. Block v1 无前缀压缩、无块压缩且块内 O(N) 线性扫描** | `tiering-storage/.../storage/cold/Block.java` | `HEADER_SIZE=17 B`，每条记录固定 **`41 B`** 元数据头（`1B type + 4B kLen + 4B vLen + 4×8B ts/ver`），即使 `expire == -1`（99% 无 TTL 键）与 `create == update` 亦完整落盘；键无前缀共享、无载荷压缩；`Block.findEntry()` 从第 0 条线性扫描至末尾（4 KiB 块约 35–50 条，平均扫 25 条）。`v7.0.1` 场景 S2（紧内存 16 MiB + 40 MiB 热冷混合）中 `ColdStorageEngine.readEntryWithCache` 仍占 **`9.1%`** Inclusive CPU。 |
| **4. `BlockCache` 分片 `synchronized` 串行化热块并发读** | `tiering-storage/.../cache/block/BlockCache.java` (`S3FifoShard`) | 16 分片 S3-FIFO 的 `get()` 与 `query()` 使用排他 **`synchronized`** 锁包裹整个 `Block.findEntry()` 查找过程；多核并发点查同一分片/同一热块时完全串行，且与 `ColdStorageEngine` 已升级的 `ReentrantReadWriteLock` 形成读并发断层（`v6.3.0` 8 线程并发冷读基线 `115K–136K ops/s`）。 |

### 1.1 只读实勘识别的隐性约束（Hidden Constraints）
1. **Wave 10C 4 KiB 堆外桶红线**：`Wave10CStoragePoolAndFenceTest` 硬断言 `ColdStorageEngine.Config.defaults(dir)` 下 `2,000` 条 64B 重复值（`"v".repeat(64)`）写入后，采样读取命中 `> 20` 个块且 `tracker.liveBytes() == cachedBlocks * 4096L`。因此 Block v2 **必须按未压缩块大小 `<= blockTargetBytes`（4,096 B）切块**，且 `BlockCache` 缓存解压后的 Block v2（guaranteed `<= 4,096 B`），严禁按压缩后体积拼出超大解压块导致 16K/64K 桶溢出或块数坍塌。
2. **16 分片契约**：`B3WalAndColdPerfTest` 硬断言 `new BlockCache(new CachePolicy(1024), pool).shardCount() == 16`，`MAX_SHARDS = 16` 不可随意上调。
3. **`v6.5.1 P0-05` 空字符串存活值 vs 墓碑语义**：`Block v2` 必须严格区分 `deleted=false, valueLen=0`（返回非 `null` 空 `byte[0]`）与 `deleted=true`（返回 `null`）。
4. **`v6.5.1 P0-10` 堆外零 UAF 铁律**：`BlockCache` 升级读写锁后，任何 `memoryPool.release(node.buffer)`（`evictNode`/`invalidate`/`clear`）必须持有分片 `writeLock()`，而 `get()`/`query()` 必须在整个 `node.buffer` 访问期间持有 `readLock()`，**绝不可使用 `StampedLock.tryOptimisticRead()` 读取池化堆外内存**。
5. **`ConsistentSnapshotManager` 与 `PitrRecoveryCoordinator` 接线**：
   - `ConsistentSnapshotManager.createSnapshot()` 在 Phase 2.2 直接构造 `SSTableWriter` 落盘 `pendingEntries`，`ColdSnapshotPin` 需透传 `SstableFormatOptions` 以保证快照 `pending` 落盘同样遵守回退开关；
   - `SnapshotVerifier` 通过 `Manifest.readState()` 与 SHA-256 校验 `.sst`，不依赖 Footer 内部版本；
   - `PitrRecoveryCoordinator` 经 `ColdStorageEngine` 打开恢复目录，需无缝混读历史 v1 与新建 v2 SSTable；
   - `VectorIndexMmapReader` 复用 `BlockCache.get()`/`put()`，`BlockCache` 公共签名与语义必须 100% 保持不变。
6. **多模块 API 源兼容性**：全仓 30+ 处测试调用 5 参 `new ColdStorageEngine.Config(...)` 与 5 参 `new SSTableWriter(...)`，新增格式配置须通过重载构造保持 100% 源码兼容；`SSTableReaderTest` / `MmapReaderTest` 的 `bytes[100] ^= 0x01` 损坏注入与 `ColdStorageHardeningTest` 的 0 条目空 SSTable 边界均须 100% 兼容。
7. **全局红线校验**：零第三方新增依赖（`tiering-storage/pom.xml` 保持纯 JDK 25 + `tiering-protocol`）；`SpotBugs High = 0 bugs`；`Trivy 0-CVE`；`kernel-coverage-gate`（`LINE >= 80%`、`BRANCH >= 70%`）；`jdk.VirtualThreadPinned = 0`。

---

## 2. 方案对比与权衡（Design Options & Trade-offs）

### 2.1 Bloom Filter 方案对比（B2）

| 维度 | Option A：保持 v1 全局 FastRange Bloom | Option B（推荐）：**64B Cache-Line Blocked Bloom v2**（`512 bit = 8 longs`，单 Pass 8B-Word Hash + 位切片探测 + CRC32C） | Option C：Ribbon / XOR Filter |
| :--- | :--- | :--- | :--- |
| **探测缓存行访问** | 2–7 条随机缓存行 | **严格 1 条 64B 缓存行**（大表 L3/DRAM 缺失 `-70%~85%`） | 1–2 条缓存行 |
| **FPR（10 / 10.5 bits/key）** | `0.82%`（10 bpk） | 精确泊松解：`k=6` 时 **10.0 bpk → `0.9576%`**；**10.5 bpk → `0.7810%`**（`< 1%`） | ~0.7%（省 ~25% 空间） |
| **构建速度与复杂度** | 低（在线流式 `put`） | **极快**（在线流式 `put`，无需额外键缓冲，零大内存暂存） | 高（高斯消元需全量键集合入内存，大表 OOM 风险） |
| **兼容性与可靠性** | 无 CRC32C | 独立 `"TKBF"` v2 头 + **CRC32C 校验**；v1 `BloomFilter` 完整保留只读兼容 | 复杂，实现/维护成本高 |

> **决策**：采用 **Option B（`bloomBitsPerKey = 10.5` 默认值）**。64B Blocked Bloom 保持流式 O(1) 辅助内存写入（适配 `SSTableWriter` 流式写盘模型），将大表阴性/阳性探测压缩至单一 CPU 缓存行，并消除逐字节 FNV-1a 与无校验位翻转隐患。`BlockedBloomFilter` 严格按调用方传入的 `bitsPerKey` 分配块数；`ColdStorageEngine.Config.defaults()` 默认采用 `10.5`（仅 `+5%` / 每 100K 键 `+6 KiB`），使精确理论 FPR 降至 **`0.7810%`**（严格优于 v1 的 `0.82%`，且彻底消除 100K 样本测试统计抖动）。

### 2.2 Block v2 压缩与 BlockCache 缓存形态对比（B3）

| 维度 | Option A（推荐）：**BlockCache 缓存已校验且解压的 Block v2（前缀差分 + Restart 数组，`<= 4 KiB`）** | Option B：BlockCache 缓存磁盘压缩态 LZ4 字节 | Option C：仅做前缀差分 + Restart，不做 LZ4 |
| :--- | :--- | :--- | :--- |
| **热块命中 CPU / 分配** | **0 解压 + 0 CRC + 0 堆分配（Restart 二分 + LCP 跳过）** | 每次命中需 LZ4 解压 + 4 KiB 临时缓冲 | 0 解压，但磁盘体积降幅少 30–60% |
| **BlockCache 有效键容量** | 比 v1 **提升 `1.5× ~ 2.1×`**（前缀差分 + 紧凑变长元数据） | 提升 `2.5× ~ 4×`（但高并发热读 CPU 飙升） | 提升 `1.5× ~ 2.1×` |
| **磁盘占用 & OS 页缓存** | 磁盘压缩 **`-40% ~ -70%`**，冷读 I/O 大幅缩减 | 同左 | 仅 `-25% ~ -45%` |
| **Wave 10C 4K 桶兼容** | **100% 命中 4 KiB 桶**（按未压缩 `<= 4096 B` 切块） | 命中 4K 桶但每次读有额外解压拷贝 | 100% 命中 4 KiB 桶 |

> **决策**：采用 **Option A**。冷盘享受 LZ4 体积与 I/O 收益，热缓存享受 0 解压 + 0 CRC + 0 分配的 O(log R) 原位二分；对随机/加密不可压缩载荷自动退回 `COMPRESSION = NONE`（零无效 CPU 与零膨胀）。

### 2.3 `BlockCache` 分片与冷层并发锁方案对比（含 JFR 实证调优）

| 维度 | Option A（初版）：`ReentrantReadWriteLock` + `VarHandle` 饱和懒写 `freq` | Option B（最终 JFR 实证定版）：**64B 隔离 16 分条悲观 `StampedLock`（`S3FifoShard` + `ColdStorageEngine` 双层分条，`readLock()`/`writeLock()`）+ 正交分片哈希 + `queryReadOnly` 预建只读视图** | Option C：`StampedLock` 乐观读 |
| :--- | :--- | :--- | :--- |
| **`P0-10` 零堆外 UAF** | 100% 严格保证 | **100% 严格保证**（严禁 `tryOptimisticRead()`，`memoryPool.release()` 严格在全分条 `0..15` `writeLock` 内） | **❌ 违背红线**（并发 `release` + 复写致堆外脏读/UAF） |
| **64 线程 `ThreadLocal` 与单锁 CAS 墙** | JFR 实测 17 把 `RRWL` 触发 **`36.4%` CPU + `2.7 GB`** `ThreadLocalHoldCounter` 冲突；单把 `StampedLock` 仍受限于 `~6.4M ops/s` 单缓存行 CAS 墙 | **0 `ThreadLocal`、0 `asReadOnlyBuffer()`、0 `duplicate()`**，单热块 64 线程并发读均匀分散至 16 条 64B 隔离缓存行（实测 **`24.26M ops/s` / `6.40×`**） | 不可用 |
| **虚拟线程、重入与死锁安全** | 0 `VirtualThreadPinned` | **0 `VirtualThreadPinned`**；`Block.findEntry` 为纯只读叶子查找无回调重入风险，写路径按 `0..15` 严格升序加全条写锁（逆序释放）数学无死锁 | 不可用 |

> **决策**：初版落地 `ReentrantReadWriteLock` 后经 3 轮 JDK 25 JFR 实测：第一轮捕获 17 把 `RRWL` 的 `ThreadLocalHoldCounter` 占 `36.4%` CPU 与 `2.7 GB` 分配；第三轮进一步捕获单把 `S3FifoShard` 悲观 `StampedLock` 在 64 线程同热块下撞上 `~6.4M ops/s` 单缓存行 CAS 墙，以及 `BlockCache.shardFor` 低 4 位与 `HashMap.hash()` 冲突导致的红黑树退化。遂演进为 **Option B（双层 64B 隔离 16 分条悲观 `StampedLock` + 高 4 位正交分片哈希 + `queryReadOnly` 预建只读视图）**：严守 **0 `tryOptimisticRead()`**、`P0-10` 零堆外 UAF、写路径 `0..15` 升序全条写锁防死锁、`Block.findEntry` 叶子读无重入风险与零虚拟线程钉死红线。

---

## 3. 详细设计与数据/线格式（Detailed Design & On-Disk Format）

### 3.1 定长 45B Footer v2（自描述扩展位）

`SSTableWriter.FOOTER_SIZE` 保持 **`45` 字节不变**（大端序）。任何读取器始终从文件末尾 `fileSize - 45` 读入 45 字节，先验证 `MAGIC == 0x544B5346 ("TKSF")` 与 `CRC32C([0..37))`，再按 `VERSION` 分派：

```text
=== Footer v1（45 B，存量只读 + 回退写入 100% 保持不变）===
Offset  Len   Field
 0       4    MAGIC        = 0x544B5346 ("TKSF")
 4       1    VERSION      = 1
 5       8    indexOffset  (int64)
13       8    indexSize    (int64)
21       8    bloomOffset  (int64)
29       8    bloomSize    (int64)
37       8    CRC32C       (int64, 覆盖 [0..37))

=== Footer v2（定长 45 B，复用 indexSize / bloomSize 闲置高 4 字节）===
Offset  Len   Field
 0       4    MAGIC        = 0x544B5346 ("TKSF")
 4       1    VERSION      = 2
 5       8    indexOffset  (int64, 支持 >> 2 GiB SSTable)
13       4    indexSize    (int32, 0 <= size <= Integer.MAX_VALUE)
17       1    bloomFormat  (uint8: 1 = BLOOM_V1_LEGACY, 2 = BLOOM_V2_BLOCKED_64B)
18       1    blockFormat  (uint8: 1 = BLOCK_V1,        2 = BLOCK_V2_PREFIX_RESTART)
19       1    compression  (uint8: 0 = NONE,            1 = LZ4_PURE_JAVA)
20       1    flags        (uint8: 保留位，v2.0 必须为 0；非 0 则 Fail-Closed 拒读)
21       8    bloomOffset  (int64, 支持 >> 2 GiB SSTable)
29       4    bloomSize    (int32, 0 <= size <= Integer.MAX_VALUE)
33       4    reserved     (int32: 保留位，v2.0 必须为 0；非 0 则 Fail-Closed 拒读)
37       8    CRC32C       (int64, 覆盖 [0..37))
```

- **Fail-Closed 边界守卫**（`SSTableReader.open` & `MmapSSTableReader.open` 统一收口）：
  - 校验 `fileSize >= 45`（补齐 `MmapSSTableReader` 原先缺失的短文件检查）；
  - 校验 `indexOffset >= 0 && indexSize >= 0 && indexOffset + indexSize <= fileSize - 45`；
  - 校验 `bloomOffset >= 0 && bloomSize >= 0 && bloomOffset + bloomSize <= fileSize - 45`；
  - 校验 `bloomFormat ∈ {1, 2}`、`blockFormat ∈ {1, 2}`、`compression ∈ {0, 1}`、`flags == 0`、`reserved == 0`；任何越界或未知扩展位一律抛出 `ColdCorruptionException`。

### 3.2 B2：64B Cache-Line Blocked Bloom（`BlockedBloomFilter` + `KeyFilter`）

- **抽象接口**：新增 `io.tieringkv.storage.cold.filter.KeyFilter`（`put(byte[])`、`mightContain(byte[])`、`serialize()`、`byte formatId()`），由既有 `BloomFilter`（v1，`formatId = 1`，**原序列化格式与公开 API 零改动**）与新建 `BlockedBloomFilter`（v2，`formatId = 2`）共同实现。
- **内存布局**：
  - 每块 = **64 字节 = 512 bit = 8 个连续 `long`**；
  - `numBlocks = Math.max(1, (int) Math.ceil(expectedInsertions * bitsPerKey / 512.0))`；
  - `long[] words = new long[numBlocks * 8]`；
  - `hashCount = Math.max(1, Math.min(14, (int) Math.floor(bitsPerKey * 0.62)))`（在 `10.0–11.0 bpk` 下精确取最优点 **`k = 6`**，在 `12 bpk` 下取 `k = 7`）。
- **单 Pass 8B 字宽哈希 + 零乘法 9-bit 位切片探测**：
  - 使用标准 JDK `MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN)` 每次读取 8 字节（零 Unsafe、零依赖），输出 64-bit 全雪崩 `h1` 并由 `fmix64(h1 ^ 0x9e3779b97f4a7c15L)` 派生 `h2`；
  - 缓存行定位（FastRange 零除法）：`int blockIdx = (int) (((h1 >>> 32) * numBlocks) >>> 32); int base = blockIdx << 3;`
  - 块内 `k` 次位探测：每 7 次探测从 64-bit `state = h2` 直接右移提取 7 组互不重叠的 9-bit 位置 `bit = (int) (state & 511L)`（`state >>>= 9`；若 `k > 7`，每 7 步用 `fmix64(state ^ h1)` 刷新状态），测试 `words[base + (bit >>> 6)] & (1L << (bit & 63))`；首次遇 0 立即短路返回 `false`，所有探测均命中同一 64B 缓存行。
- **序列化格式（`"TKBF"` v2 + 全载荷连续 CRC32C）**：
  ```text
  [MAGIC "TKBF" 4B (0x544B4246)][VERSION = 2 (1B)][CRC32C (8B, 覆盖 [13..end))]
  [HASH_COUNT (1B)][RESERVED = 0 (2B)][NUM_BLOCKS (4B)][WORDS: numBlocks * 8 * 8B (Big-Endian)]
  ```
  - 头部固定 `20 B`；反序列化校验魔数、版本、长度精确等于 `20 + numBlocks * 64L` 与 `CRC32C`，并拒绝 `numBlocks <= 0` 或 `hashCount <= 0`。

### 3.3 B3：Block v2（前缀差分 + 紧凑元数据 + Restart 二分 + 纯 Java LZ4）

#### 3.3.1 Block v2 头部与载荷结构
复用 `Block.MAGIC = 0x544B4442 ("TKDB")`，按字节偏移 4 的 `VERSION`（`1` vs `2`）无缝区分：

```text
=== Block v2 外层封装（23B Header + Payload）===
Offset  Len   Field
 0       4    MAGIC            = 0x544B4442 ("TKDB")
 4       1    VERSION          = 2
 5       4    ENTRY_COUNT      (int32, >= 0)
 9       8    CRC32C           (int64, 覆盖 [17 .. blockLen) 含压缩标记/解压长与磁盘载荷)
17       1    COMPRESSION      (uint8: 0 = NONE, 1 = LZ4_PURE_JAVA)
18       1    RESTART_INTERVAL (uint8: 默认 8，有效范围 [1, 255])
19       4    UNCOMPRESSED_LEN (int32: 解压后 Body 精确字节数；解压炸弹上限校验)
23       *    PAYLOAD          (COMPRESSION=0 时长度 == UNCOMPRESSED_LEN；
                                COMPRESSION=1 时为纯 Java LZ4 Raw Block 流)
```

#### 3.3.2 未压缩 Body 布局（前缀差分 + Restart Array）
```text
[Entry 0 (Restart 0: sharedLen == 0)]
[Entry 1 .. Entry R-1]
[Entry R (Restart 1: sharedLen == 0)]
...
[Restart Offsets: int32[numRestarts]]   // 相对 Body 起始（offset 23）的字节偏移，大端序
[NUM_RESTARTS: int32]                   // Body 最后 4 字节
```
单条 Entry 紧凑编码（将 `unsharedKeyBytes` 置于元数据之前，使 Restart 二分无需跳过元数据即可直比键）：
```text
[sharedLen       : unsigned VarInt32]   // 重启点恒为 0；否则为与前一键最长公共前缀长度
[unsharedLen     : unsigned VarInt32]   // key.length - sharedLen
[valueLen        : unsigned VarInt32]   // 存活空串为 0；墓碑为 0
[unsharedKeyBytes: byte[unsharedLen]]   // 紧跟长度之后，支持 Restart 原位无拷贝比较
[flags           : 1B]                  // bit0=deleted, bit1=hasExpire(expire!=-1),
                                        // bit2=sameCreateUpdate(update==create), bit3..7=0
[createTimestamp : ZigZag VarInt64]
[updateDelta     : ZigZag VarInt64]     // 仅当 sameCreateUpdate==0 时写入 (update - create)
[expireTimestamp : ZigZag VarInt64]     // 仅当 hasExpire==1 时写入
[version         : ZigZag VarInt64]
[valueBytes      : byte[valueLen]]      // deleted==true 时不写入；deleted==false 且 valueLen==0 返回 new byte[0]
```

#### 3.3.3 零堆分配 `Block.findEntry`（Restart 二分 + 增量 LCP 跳过定理）
1. **缓存前准备（`Block.verifyAndDecompress(ByteBuffer raw)`）**：
   - 若为 Block v1 或 Block v2（`COMPRESSION=0`）：校验 CRC32C 后**零拷贝原样返回 `raw`**；
   - 若为 Block v2（`COMPRESSION=1`）：先校验磁盘字节 CRC32C 与 `UNCOMPRESSED_LEN <= MAX_UNCOMPRESSED_BLOCK_BYTES`（`64 MiB`，防畸形块 OOM），再解压出 `23 + UNCOMPRESSED_LEN` 字节（头部 `COMPRESSION` 置为 `0` 并重算未压缩载荷 CRC32C 以保证自洽，缓存命中仍走 `verifyChecksum=false` 快速路径免重算），放入 `BlockCache`；任何异常路径确保零堆外泄漏；
   - 严格 Fail-Closed 畸形解码防护：超长 VarInt（32 位 > 5B / 64 位 > 10B）、`sharedLen > prevKey.length`、`restartOffset` 越界或非单调、非空块 `numRestarts <= 0`、`flags` 未知保留位及 LZ4 非法偏移均统一抛出 `ColdCorruptionException`，严禁裸抛 `BufferUnderflowException` / `IndexOutOfBoundsException`。
   - `SSTableWriter` 精确累计未压缩 Block v2 字节数（`23 + entriesBytes + restartCount * 4 + 4`），即将超过 `blockTargetBytes`（4,096 B）前立即刷块，确保所有标准解压块 **100% `<= 4,096 B`** 命中 `DirectBufferPool` 4K 桶。
2. **Restart 二分查找（8B 大端 SWAR 比较 + 同步 LCP）**：
   - 从 Body 末尾读 `numRestarts`，在 `[0, numRestarts - 1]` 二分；每个重启点 `sharedLen == 0`，使用标准 JDK `VarHandle` 8 字节大端字宽 + `Long.numberOfLeadingZeros(a ^ b) >>> 3` 直接对 `ByteBuffer` 中的 `unsharedKeyBytes` 与 `targetKey` 做无符号字典序比对并同步产出精确 `LCP`（**0 分配**），缓存命中重启桶的位置与 `LCP` 避免二次解析（若 `targetKey < restartKey[0]` 立即返回 `null`）。
3. **桶内最多 `R=8` 步增量 LCP 扫描（0 键缓冲区分配）**：
   - 维护 `matchedPrefix = LCP(prevKey, targetKey)`：
     - `sharedLen > matchedPrefix`：`curKey < targetKey` 必然成立，直接跳过本条（0 字节键比较）；
     - `sharedLen < matchedPrefix`：`curKey > targetKey` 必然成立，**立即提前终止返回 `null`**；
     - `sharedLen == matchedPrefix`：从 `targetKey[sharedLen]` 起逐字节对比 `unsharedKeyBytes`；若相等则精确命中（直接 `targetKey.clone()` 还原键，无需维护前缀重建数组），解码元数据与值返回 `KeyValueEntry.fromOwned(...)`。

#### 3.3.4 纯 Java LZ4 块编解码器（`Lz4BlockCodec`，零第三方依赖）
- 严格遵循标准 LZ4 Raw Block 格式（`Token (litLen_hi4 | matchLen_lo4)` + 扩展长度 + Literals + 2B LE Offset + 扩展 MatchLen）；
- **压缩端**：`VarHandle` 4B/8B 向量化读比、`int[4096]`（16 KiB）哈希表由 `SSTableWriter` 实例私有复用（杜绝虚拟线程 `ThreadLocal` 泄漏）；内置不可压缩加速步进 `step = 1 + (attempts >>> 6)`；若压缩后体积未节省至少 `max(16, rawLen >>> 4)`（~6.25%），自动回退 `COMPRESSION = NONE (0)`；
- **解压端**：直接从 `ByteBuffer`（兼容 `MappedByteBuffer` / `DirectByteBuffer`）解压至目标 `byte[]`（无需先拷贝压缩数组）；支持重叠匹配（`offset < matchLen`，如 RLE 填充）；任何越界、`offset == 0`、`offset > dstPos` 或最终解压长度不等于 `UNCOMPRESSED_LEN` 均抛出 `ColdCorruptionException`（严禁裸抛 `IndexOutOfBoundsException`）。

### 3.4 `BlockCache` 与冷层读写锁升级（分条悲观 `StampedLock` + 正交分片哈希）
- 将 `S3FifoShard` 分片锁升级为无 `ThreadLocal` 的 64B 缓存行隔离 **16 分条悲观 `StampedLock`**（保持 `MAX_SHARDS = 16`，**严禁调用 `tryOptimisticRead()`**），同时将 `ColdStorageEngine` 全局单把 `ReentrantReadWriteLock` 升级为 64B 缓存行隔离的 16 分条悲观 `StampedLock[]`（读路径按 `Thread.threadId() & 15` 独立读锁，写路径按 `0..15` 严格升序加齐写锁），并将 `rangePrunedTables` 升级为 `LongAdder`；`CacheKey` 采用 splitmix64 雪崩哈希且 `BlockCache.shardFor` 使用高 4 位选分片（与 `HashMap.hash()` 低位严格正交，杜绝 15/16 桶空闲与红黑树退化）：
  - **共享读路径（`get`、`query`、`queryReadOnly`、`size`）**：仅获取本线程所属分条的悲观 `readLock()`，即使 64 线程同时轰炸同一热块也无单锁状态字 CAS 缓存行乒乓；`Node` 写入时预建不可变大端 `readOnlyView`，`ColdStorageEngine` 通过 `TableSlot[]` 直取 `SSTableReader`、预建 `CacheKey[]` 与 `queryReadOnly(cacheKey, key, Block::findEntryCached, CACHE_MISS)` 实现零 `asReadOnlyBuffer()`、零捕获 Lambda 与零 `duplicate()` 查找；`Node.freq` 改为 `volatile int freq` 并通过静态 `VarHandle` 饱和懒更新（达到 `MAX_FREQ=3` 后进入纯只读稳态，0 CAS、0 缓存行失效）；
  - **独占写路径（`put`、`invalidate`、`clear` 及内部 `evictNode`）**：按 `0..N-1`（标准分片 `0..15`）严格升序加齐该分片全部写锁（逆序释放）；所有 `memoryPool.release(node.buffer)` 严格在全分条 `writeLock` 内执行，`P0-10` 零堆外 UAF 铁律 100% 保持；
  - **重入与全局锁序**：锁内 `Block.findEntry` / `Block.findEntryCached` 为纯只读叶子操作无任何回调重入风险；全局锁序固定为 `ColdStorageEngine.rwStripes[0..15]` → `BlockCache.S3FifoShard[0..15].readStripes[0..15]`（严格升序）→ `MemoryPool`（无锁 CAS），永不反转，数学无死锁。

---

## 4. 一键回退开关与配置接入（Kill Switch & Rollback Plan）

提供严格紧急覆写优先级：**显式编程构造参数（单测用） > JVM `-D` 系统属性 > 环境变量 > YAML (`config/application.yaml`) > 默认值**，确保容器挂载默认 YAML 后注入 `TIERING_SSTABLE_FORMAT=v1` 或 `-Dtiering.sstable.format=v1` 必能立即压过 YAML 生效：

| 配置维度 | YAML (`config/application.yaml`) | 环境变量 | JVM 系统属性 | 默认值 | 回退效果 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **SSTable 写入格式版本** | `storage.sstable-format-version` (`1` \| `2`) | `TIERING_SSTABLE_FORMAT` (`v1` \| `v2` \| `1` \| `2`) | `-Dtiering.sstable.format=v1\|v2` | `v2` | 设为 `v1` 后所有新 Flush、Compaction 与快照 `pending` 落盘立即写回标准 **v1（Footer v1 + Bloom v1 + Block v1）**，读路径仍 100% 双版本兼容 |
| **Block v2 压缩算法** | `storage.sstable-compression` (`lz4` \| `none`) | `TIERING_SSTABLE_COMPRESSION` | `-Dtiering.sstable.compression=lz4\|none` | `lz4` | 设为 `none` 后保留前缀差分与 Restart 二分，关闭 LZ4 压缩 |
| **Block v2 Restart 间隔** | `storage.sstable-restart-interval` (`1..255`) | `TIERING_SSTABLE_RESTART_INTERVAL` | `-Dtiering.sstable.restart-interval=8` | `8` | 调整块内二分粒度（4 KiB 块实测 JFR 调优：`8` 较 `16` 将桶内平均线性扫描减半且 LZ4 体积开销 `<0.3%`） |

- **安全降级保障**：
  1. 非法配置值在 `TieringConfig.validate()` / `SstableFormatOptions.parse()` 阶段 **Fail-Closed** 抛出 `IllegalArgumentException`；
  2. 存量 v1 SSTable 与 S3 PITR 归档在任何开关组合下均 **100% 无损可读**；
  3. 若需将线上集群安全回退至 `v7.0.x` 旧二进制，先切换 `TIERING_SSTABLE_FORMAT=v1` 并触发一次全量 Compaction，即可使磁盘全部 SSTable 收敛为 100% v1 格式。

---

## 5. 证伪测试计划（Falsification Test Plan）

新增专项证伪测试集（覆盖 `tiering-storage` 与 `tiering-server`），专攻边界、损坏、并发与跨版本兼容：

1. **B2 Blocked Bloom 证伪**：
   - `100,000` 键写入 + `1,000,000` 阴性探测：**0 假阴性**、实测 FPR 严守 `< 1.0%`；
   - 序列化/反序列化一致；单字节位翻转、截断、篡改魔数/版本/`numBlocks` 均抛出 `ColdCorruptionException`；
   - 极端小表（1 键 / 0 键）与高 `bitsPerKey`（`k > 7`，验证状态刷新路径）正确无假阴性。
2. **Footer v2 与 v1 黄金文件向前兼容证伪**：
   - 使用显式 `v1` 模式写出真实 `.sst` 黄金文件（并锁定其字节级 v1 Footer/Bloom/Block 签名），再用默认 v2 引擎（`SSTableReader` + `MmapSSTableReader` + `ColdStorageEngine` + `DiskIterator`）打开、点查、范围迭代、与新写 v2 表混合 `compactAll()` / `compactLeveled()`，校验 100% 无损；
   - **S3 PITR 跨版本恢复证伪**：以 v1 格式生成 `ConsistentSnapshotManager` 基线快照 + WAL 归档，切至 v2 引擎执行 `PitrRecoveryCoordinator.recover()`，断言冷热键、空串值、墓碑与 TTL 100% 一致且 `SnapshotVerifier.verify()` 全绿；
   - Footer v2 未知版本（`ver=3`）、非零 `flags`/`reserved`、越界 `indexOffset`/`bloomOffset`、短文件（`< 45 B`，同时覆盖 `SSTableReader` 与 `MmapSSTableReader`）、CRC 篡改全部 Fail-Closed 抛 `ColdCorruptionException`。
3. **B3 Block v2 前缀差分 / LZ4 / Restart 二分证伪**：
   - 覆盖全部特殊数据形态：长公共前缀键（40B 共享前缀）、无前缀随机二进制键（含 `0x00`/`0x80`/`0xFF`）、空字符串存活值（`new byte[0]`，`P0-05`）、墓碑（`value == null`）、带 TTL / 无 TTL / `create != update` / 负时间戳、超单块巨型值（`> 4 KiB` 单条记录）、`0` 条目空表（全墓碑 Compaction）；
   - **纯 Java LZ4 专项证伪**：高重复 RLE（`offset == 1` 重叠匹配）、中等结构化 JSON 负载（验证体积显著压缩）、加密/高熵随机字节（验证自动回退 `COMPRESSION = NONE` 无膨胀）、解压炸弹伪造 `UNCOMPRESSED_LEN = Integer.MAX_VALUE` 与恶意截断/非法 `offset=0`/`offset > dstPos` 均精准抛 `ColdCorruptionException`；
   - **Wave 10C 4 KiB 堆外桶不退化**：验证 Block v2 + LZ4 经 `BlockCache` 加载后 100% 命中 `4,096 B` 桶。
4. **`BlockCache` 读写锁并发与 `P0-10` 零 UAF 证伪**：
   - 32–64 线程高并发 `query()` / `get()` 与后台持续 `put()` + 驱逐 + `invalidate(tableId)` + `clear()` 极限交错压测（100 万+ 操作）：**0 异常、0 损坏读、0 UAF、0 死锁**；
   - 验证 `MemoryPool` 释放计数与活跃字节数在 `clear()` 后精确归零（零堆外泄漏）；
   - Kill Switch 测试：`TIERING_SSTABLE_FORMAT=v1` / `TIERING_SSTABLE_COMPRESSION=none` 下写入字节确实为 v1 / 未压缩 v2。

---

## 6. 定量 Go/No-Go 验收门禁与验证命令（Quantified Gate & Validation）

### 6.1 WSL2 原生 `ext4` 3 轮交替 A/B（`A1 → B1 → A2 → B2 → A3 → B3`）与 JDK 25 JFR 门禁

对比基线：`A = develop (Wave 10C @ 06f8752b)` vs `B = feat/v7.1-wave10d-sstable-v2-and-blockcache-rwlock`（全场景 `errors = 0`，报告归档至 `docs/benchmark/v7.1.0-wave10d-report.md`）：

| 验收场景 | 核心量化指标 | Go/No-Go 门禁 |
| :--- | :--- | :--- |
| **1. 大表 Bloom 阴性探测（1M 键 × 10M 阴性探针）** | `ns/probe` / 吞吐（`BlockedBloomFilter` v2 vs `BloomFilter` v1）、实测 FPR | 探测吞吐 **`>= +40%`**（延迟 `-30%+`），**0 假阴性**，FPR **`< 1.0%`** |
| **2. Block v2 压缩比与冷盘空间（前缀键 + JSON/日志混合 100K 键）** | `.sst` 磁盘体积、BlockCache 单位 4 KiB 块容纳键数 | 磁盘体积 **`-35% ~ -65%`**（随机不可压数据膨胀 **`<= 2%`**），单块容纳条目 **`>= 1.4×`** |
| **3. 块内点查（Block v2 Restart 二分 vs Block v1 线性扫描）** | 单块点查吞吐 / P99、`jdk.ObjectAllocationSample` 块搜索分配 | 块内点查 **`>= +30%`**，未命中搜索分配 **`0 B`** |
| **4. 16–64 线程高并发冷层 `BlockCache` 热点读（`COLD_CONCURRENT_GET`）** | 并发吞吐、P50/P99、`jdk.JavaMonitorEnter` 锁竞争、`DirectBufferPool` 4K 桶命中率 | 吞吐 **`>= +50%`**（64 线程同分片热块场景 **`>= 2×`**），`JavaMonitorEnter` 归零，4K 桶命中 **`100%`** |
| **5. 端到端冷热混合 RESP2 压测（紧内存冷读 + 后台 Flush/Compaction）** | `ops/s`、P99、`jdk.ObjectAllocationSample`、`jdk.VirtualThreadPinned` | 吞吐无回退且冷读分配进一步下降或持平，**`VirtualThreadPinned = 0`**，`err = 0` |

### 6.2 本地 WSL2 与远端 Linux CI 验证命令

```bash
# 1. WSL2 原生 ext4 单元测试与 SpotBugs High（0 bugs）
mvn -B -pl tiering-storage,tiering-server -am -Dsurefire.excludedGroups=benchmark test
mvn -B -pl tiering-storage,tiering-server -am -DskipTests test-compile jar:test-jar \
  com.github.spotbugs:spotbugs-maven-plugin:check -Dspotbugs.threshold=High -Dspotbugs.failOnError=true

# 2. 合并后远端 Linux CI 必须 26/26 全绿，重点核验：
#    - kernel-coverage-gate (LINE >= 80%, BRANCH >= 70%)
#    - spotbugs-high (0 bugs)
#    - security-scan (Trivy 0-CVE)
#    - jepsen-e2e / block-device-chaos / helm-cluster-pitr-kind-e2e / docker-compose-s3-e2e
```
