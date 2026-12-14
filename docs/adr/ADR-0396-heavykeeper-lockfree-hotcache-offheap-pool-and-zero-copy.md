# ADR-0396: Wave 10C — HeavyKeeper 热键统计、无锁分段 Epoch 热读缓存、堆外池 4× 修复、零拷贝 `putOwned` 与冷层围栏剪枝

- **状态**：Accepted（`v7.1.0` · Wave 10C · 主线 B 第一波）
- **前置**：[ADR-0025](ADR-0025-hot-key-detection-and-local-read-cache.md)（热点检测与读缓存）、[ADR-0027](ADR-0027-direct-buffer-memory-pool.md)（堆外缓冲池）、[ADR-0328](ADR-0328-hot-key-cache-version-validation.md)（热缓存版本新鲜度校验）、[ADR-0351](ADR-0351-storage-decorator-atomic-delegation.md)（装饰器原子透传）

---

## 1. 源码实勘发现的 5 个真实瓶颈

1. **`AccessCounter` 离散 Map 膨胀与 `HotKeyDetector` 全清悬崖**：`AccessCounter` 使用 `ConcurrentHashMap<HotKeyBytes, HotKeyEntry>`（默认 `100,000` 条目），在 100K 随机扫描下占用约 **`16.8 MB`** 堆并触发 `O(100K)` 驱逐毛刺；`HotKeyDetector` 超 `maxHotKeys` 时直接调用 `hotKeys.clear()` 清空全部热键引发缓存雪崩。
2. **`HotKeyReadCache.get()` 隐性争抢 `MemTable` 分段读锁**：即使命中本地热缓存，每次 `get()` 仍调用 `storage.versionOf(key)` → `MemTable` 获取 `Segment.lock.readLock()` 并做完整跳表查找，在高并发 Zipf 热点读下导致 `ReentrantReadWriteLock` 状态字缓存行乒乓（MESI 失效）。
3. **`DirectBufferPool` 4 KiB 块 100% 溢出至 16 KiB 桶（浪费 75% 堆外内存）**：`ColdStorageEngine` 默认 `blockTargetBytes = 4096`，但 `SSTableWriter.writeEntry()` 未计入 `Block.HEADER_SIZE (17B)` 且在超限**后**才刷块，导致所有数据块实际为 `4,113–4,350 B`，在 `DirectBufferPool.SIZE_CLASSES = {4096, 16384, ...}` 中全部落入 `16,384 B` 桶；同时 `DirectBufferPool.release()` 使用 `ConcurrentHashMap<Integer, ...>` 装箱与 `O(N)` `ConcurrentLinkedDeque.size()`。
4. **`MemTable.putOwned()` 闲置未接线**：`RespDecoder.parseBulkString` 为每条命令分配独立不可变 `byte[]`，但经 `CommandEngine` → `WALStorageEngine` → `MemTable.put()` 仍对 `key`、`value` 各执行一次多余 `clone()`。
5. **`ColdStorageEngine` 缺失 `firstKey`/`lastKey` 范围围栏剪枝**：`SSTableMeta` 已持久化 `firstKey`/`lastKey`，但 `findEntryLocked()` 未做范围判定就直接打开 `SSTableReader`、查 Bloom 与 `BlockCache`。

---

## 2. 核心设计方案（零磁盘格式破坏、100% API 兼容）

### 2.1 B1：HeavyKeeper（USENIX ATC'18）替换 `AccessCounter` + 有界最小淘汰 `HotKeyDetector`
- **固定 `128 KiB` 扁平内存**：`AccessCounter` 内部改为单一 `AtomicLongArray`（默认 `D = 4` 行 × `W = 4096` 列 = `16,384` 槽位 × `8 B = 128 KiB`；自定义小容量 `maxEntries` 按 `D * W <= maxEntries` 精确缩放，确保 `trackedSize() <= maxEntries`）。
- **每槽位紧凑布局**：`(fp32 << 32) | (count32 & 0xFFFF_FFFFL)`，其中 32 位指纹 `fp32 != 0`（0 保留给空槽）。
- **指数衰减查找表**：采用论文参数 $b = 1.08$ 预计算 512 阶 16-bit 定点数衰减阈值表 `DECAY_THRESHOLD[c] = round(1.08^(-c) * 65536)`；象流（热键）在大计数下衰减概率趋近于 0，鼠流（随机扫描）迅速衰减出槽，热键召回率 $\ge 95\%$ 且零堆分配。
- **时间窗翻转与精确重置**：通过 `AtomicLong activeWindow` CAS 触发单次 L2 级顺写清零；`reset(key)` 仅清空匹配 `fp32` 的槽位，绝不误伤同桶其他键。
- **`HotKeyDetector` 消除 `hotKeys.clear()` 悬崖**：改为有界 `ConcurrentHashMap<HotKeyBytes, Long>` 记录热键观测频率，超限时仅淘汰最小频次条目（若新键频次低于当前最小热键则直接拒绝入集），彻底消灭雪崩。

### 2.2 `HotKeyReadCache` 无锁化（`MemTable` 256 分段写 Epoch）
- 在 `StorageEngine` 新增 `default long writeEpochOf(byte[] key)`（默认返回 `0` 表示不支持），全部 `AbstractStorageDecorator` 与 `WALStorageEngine` 透传；
- 在 `MemTable.Segment` 新增 `volatile long writeEpoch = 1L`，所有 12 处写锁变更路径在更新 `segment.list` 之后、释放 `segment.lock.writeLock()` 之前单调递增 `writeEpoch`；`MemTable.writeEpochOf(key)` 仅做 1 次纯 `volatile` 读（~2 ns，零锁、零跳表查找、零原子 RMW）；
- `HotKeyReadCache.get()` 命中快路径仅校验 `storage.writeEpochOf(key) == cached.storageEpoch && localInvalidationEpoch == cached.localEpoch && cached.expireAt > nowMillis`；未命中回填时执行 `preEpoch == postEpoch` 双检（防并发写竞态写入脏缓存）并用剩余 TTL 封顶 `cacheExpireAt`；底层不支持 `writeEpochOf`（返回 `0`）时无缝回落旧 `versionOf` 路径。

### 2.3 全链路 `putOwned` 所有权转移
- `StorageEngine` 新增 `default void putOwned(byte[] key, byte[] value, long ttlMillis)`（默认回落 `put`，保障直接调用 `put` 的外部测试 100% 防御拷贝不变）；
- `WriteOp` 新增 `owned` 字段与 `WriteOp.putOwned(...)` 工厂方法；全 5 个装饰器及 `WALStorageEngine` 透传 `putOwned`；`SetCommand` 与 `CommandEngine.tryParseBatchableWrite` 对 `RespDecoder` 独立分配的 `byte[]` 启用 `putOwned` / `WriteOp.putOwned`。

### 2.4 `DirectBufferPool` 4× 堆外降本 + `SSTableWriter` 精准装块
- `SSTableWriter.writeEntry` 计入 `Block.HEADER_SIZE (17B)` 并在加入条目将超过 `blockTargetBytes` 前先刷盘，保证标准块 100% `<= 4,096 B`（仍为 100% 字节兼容的 `Block v1`）；
- `DirectBufferPool.SIZE_CLASSES` 升级为 `{4096, 8192, 16_384, 65_536, 262_144}`（新块 100% 命中 `4 KiB` 桶省 **75%**，存量 `4,113 B` 旧块命中 `8 KiB` 桶省 **50%**）；内部改为定长数组 `buckets[]` + `AtomicInteger[] bucketSizes` 消除装箱与 `O(N) deque.size()`。

### 2.5 冷层 `firstKey` / `lastKey` 范围围栏剪枝
- `ColdStorageEngine.findEntryLocked` 与 `SSTableReader.get` 查表前先比较 `SSTableMeta.firstKey` / `lastKey`（无符号字典序），越界表直接跳过，避免无谓的 Reader 打开、Bloom 计算与 `BlockCache` 查询。

---

## 3. Go/No-Go 验收门禁
- **证伪测试**：
  1. 100 万高基数扫描 + 100 个热键混合：热键召回率 **`>= 95%`**、`AccessCounter` 固定堆占用 **`<= 256 KiB`**、无 `hotKeys.clear()` 悬崖；
  2. 多线程写-读竞争 + `MemTable` 直写覆盖 + 短 TTL 过期：`HotKeyReadCache` **0 过期读 / 0 脏读**；
  3. 真实 `SSTableWriter` 写盘 + `ColdStorageEngine` + `BlockCache` 缓存加载：4 KiB 目标块 **100% 命中 `4,096 B` 桶**（堆外内存直降 **75%**）；
  4. `putOwned` 零拷贝正确性与 `put` 防御拷贝回归验证；
  5. 冷层多表非重叠区间查询跳过表外 `SSTableReader` 打开与 Bloom 探测。
- **3 轮真机 A/B + JFR**：
  - `AccessCounter` 堆占用 `16.8 MB → <= 256 KiB`（**`-98%+`**）；
  - Zipf 0.99 热点读 `GET c=64` 吞吐 **`>= +20%`** 或 P99 **`-25%+`**；
  - `BlockCache` 默认配置堆外内存 **`-70% ~ -75%`**；
  - 均匀 `SET` / `MIX50` 分配下降 **`>= 8%`** 且零延迟回退；
  - `tiering-storage` + `tiering-server` 全量单测全绿、SpotBugs High **0 bugs**。
