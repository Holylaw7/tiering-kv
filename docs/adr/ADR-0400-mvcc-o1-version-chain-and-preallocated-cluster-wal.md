# ADR-0400: Wave 11B — `MvccStorageEngine` O(1) 不可变版本链与集群预分配定长 WAL（`RegionCommitLog` / `txn-meta.log`）

- **状态**：Accepted（`v7.2.0` · Wave 11B 验收通过，[v7.2.0-wave11b-report.md](../benchmark/v7.2.0-wave11b-report.md)）
- **目标版本**：`v7.2.0` · Wave 11B
- **前置决议**：
  - [ADR-0350](ADR-0350-container-level-disk-fault-injection.md)（容器级磁盘故障 Fail-Closed 与严格 WAL-before-Apply）
  - [ADR-0386](ADR-0386-cluster-safe-ts-snapshot-and-s3-manifest.md)（Safe-TS 一致快照与 S3 Manifest）
  - [ADR-0387](ADR-0387-region-commit-log-and-cluster-pitr-restore.md)（Per-Region `TKCL v1` 提交日志与离线洁净 PITR）
  - [ADR-0393](ADR-0393-centralized-iouring-direct-wal.md)（单机预分配定长段 `ext4` `fdatasync` 零 `jbd2` 元数据刷盘实证）
  - [ADR-0394](ADR-0394-cluster-hardening-2pc-parallel-and-fdatasync.md)（`FileChannel.force(false)` 与安全 MVCC GC）
  - [ADR-0398](ADR-0398-cross-region-2pc-presumed-abort-and-async-finalize.md)（2PC Presumed Abort 与 `ReentrantLock` 零钉死）
  - [ADR-0399](ADR-0399-cluster-rpc-epoll-binary-get-and-async-gateway-read.md)（Wave 11A 集群 RPC Epoll 化与异步直通读）
- **基线报告**：[v7.2.0-wave11a-report.md](../benchmark/v7.2.0-wave11a-report.md)（`develop @ a47bf93d`，远端 CI 26/26 全绿）

---

## 1. Context & Verified Baseline

### 1.1 Wave 11A 实测基线与 4-JVM JFR 瓶颈实锤

Wave 11A（[ADR-0399](ADR-0399-cluster-rpc-epoll-binary-get-and-async-gateway-read.md)）已将集群热读 `CL_GET (c=64, P=8)` 推升至 **`344,704 ops/s`（`3.98×`）**，将 Gateway 单操作分配压降 **`-73.6%`**。在同一套 4-JVM WSL2 原生 `ext4`（`OpenJDK 25.0.5.1 -XX:+UseZGC`）全写强持久 `fdatasync` 压测中，集群写路径（`CL_SET_1R` / `CL_MSET_2PC`）的真实基线与 JFR 热点已完全暴露：

| 场景 / 观测项 | `develop @ a47bf93d` 实测中位数 | JFR 精确归因与代码坐标 |
| :--- | :--- | :--- |
| **`CL_SET_1R (c=16)`** | `4,988.8 ops/s`（P50 `2.993 ms`） | 受限于单 Region `RegionCommitLog` 变长追加 `fdatasync` 与 `MvccStorageEngine` 拷贝 |
| **`CL_SET_1R (c=64)`** | `14,466.4 ops/s`（P50 `4.226 ms`） | 并发 Group Commit 下 `ext4 i_size` 增长触发每次 `fdatasync` 串行刷 `jbd2` |
| **`CL_MSET_2PC (c=16)`** | `1,635.5 ops/s`（P50 `9.232 ms`） | `2× fdatasync` 物理链路上 Metadata + Participant 双侧均承受 `i_size` 增长税 |
| **`CL_MSET_2PC (c=64)`** | `4,847.4 ops/s`（P50 `11.653 ms`） | 同上；且每笔 2PC prewrite 经 `ConflictDetector` 触发全版本链 `List.copyOf` |
| **`B3-cl-p1.jfr` 头号分配热点** | **`483.48 MB`（占总分配 `31.2%`）**，CPU `7.4%`，GC `7` 次 / `816.6 ms` | `MvccStorageEngine.appendSorted`（`MvccStorageEngine.java:273-285`）每次 `putVersion` 整表复制 `ArrayList`（单热键 `V` 次覆写产生 `O(V²)` 堆分配） |
| **`B3-cl-p1.jfr` / `p2` `FileForce`** | `p1`: `12,535` 次，`avg 1.860 ms` / `p50 1.638 ms` / `p99 4.233 ms`<br>`p2`: `4,197` 次，`avg 2.495 ms` / `p50 2.347 ms` | `RegionCommitLog.flushCommitBatchLocked`（`RegionCommitLog.java:222-264`）向变长文件尾追加写导致 `inode.i_size` 每次变更，`ext4` 退化 `fdatasync` 为 `jbd2` 元数据提交 |
| **`B3-cl-meta.jfr` `FileForce`** | `4,198` 次，`avg 2.504 ms` / `p50 2.366 ms` | `TransactionMetadataService.appendLogBatch`（`TransactionMetadataService.java:460-487`）向变长 `txn-meta.log` 文件尾追加写，同样每次触发 `ext4 i_size` 元数据提交 |

> **关键源码坐标**：
> - `tiering-cluster/src/main/java/io/tieringkv/mvcc/MvccStorageEngine.java`（L22–23, L62–165, L177–285）
> - `tiering-cluster/src/main/java/io/tieringkv/mvcc/ConflictDetector.java`（L8–16）
> - `tiering-cluster/src/main/java/io/tieringkv/mvcc/gc/BatchGcExecutor.java`（L67–119）
> - `tiering-cluster/src/main/java/io/tieringkv/mvcc/MvccGcManager.java`（L39–68）与 `MvccCompactor.java`、`PersistentMvccIndex.java`
> - `tiering-cluster/src/main/java/io/tieringkv/runtime/RegionCommitLog.java`（L80–96, L128–148, L168–361, L435–573, L642–669）
> - `tiering-cluster/src/main/java/io/tieringkv/runtime/RegionCommitLogArchiver.java`（L94–153）
> - `tiering-cluster/src/main/java/io/tieringkv/transaction/metadata/TransactionMetadataService.java`（L97–138, L425–608）

### 1.2 只读实勘暴露的 8 条隐性工程约束

1. **`block-device-chaos` 64 MiB 环回 `ext4` 盘容量红线（`scripts/block-device-chaos.sh:14`，`.github/workflows/transaction-e2e.yml:224-295`）**：
   - CI 真实块设备混沌使用 `truncate -s 64M` + `mkfs.ext4 -q -m 0`（可用约 `60 MiB`）。若单段一次性预分配 `16–64 MiB`，不仅占去混沌盘大块空间，还会令 `tiering-cluster` 200+ 创建临时日志的小单测额外执行数百 MiB 写零 `fsync`。
   - 此外，CI `disk-full` 阶段已明确注释「已有块内小追加可合法成功，新块分配必须失败」，随后 `readonly` 阶段会先停容器、再以 `ro` 重挂并重启 `metadata` / `participant-a`，验证 `SET`/`MSET` 必须 Fail-Closed 并在恢复 `rw` 后自愈。
2. **`Phase22DiskChaosTest:146-161` 与 `CoordinatorCrashRecoveryTest:173-188` 的“正常关闭后尾部追加半帧”契约**：
   - 两项存量测试均执行 `service.close()` → `Files.write(log, new byte[]{0, 0, 0, 9, 1}, APPEND)` → `TransactionMetadataService.recover(log, ...)` 并断言恢复 `t1`。
   - 若正常 `close()` 不把预分配零尾精确截断至 `logicalPos`，则测试追加的 5 字节会落在数 MiB 零尾之后，被零尾校验判定为「零区后非零损坏」而破坏既有测试。
3. **`RegionCommitLog` S3 PITR 归档与 `SIGKILL` 未封口段零尾陷阱（`RegionCommitLog.java:332-361, 460`，`RegionCommitLogArchiver.java:105-117`）**：
   - `RegionCommitLogArchiver` 每秒调用 `rotateAndSeal()` 上传 `.clog` 并登记精确 `sizeBytes` 与 `sha256`；同时在重启后扫描 `listSealedFiles()` 补传未归档旧段。
   - 若活跃段在 `rotateAndSeal()` 时不截断，S3 将每秒上传数 MiB 尾零；更隐蔽的是：**若 Participant 发生 `SIGKILL`/断电导致活跃段未封口即重启，`open()` 虽推进 `nextSegmentSeq + 1`，但旧段仍残留数 MiB 尾零**——随后 `RegionCommitLogArchiver` 通过 `listSealedFiles()` 补传时就会把带尾零文件传上 S3！
   - 并且当前 `RegionCommitLog.readSegment():460` 对 `payloadLen <= 0` 直接抛 `IOException`，无法识别崩溃后残留的预分配零尾。
4. **存量 `txn-meta.log` 无魔数且无逐帧校验和（`TransactionMetadataService.java:475-476, 547-575`）**：
   - 存量 `txn-meta.log` 仅为裸 `[4B length][payload]`。一旦启用预分配清零文件，断电半写帧不再触发物理 `EOFException`，而是读入“前半帧 + 预分配 `0x00` 字节”，若无逐帧 `CRC32C` 校验，可能被 `TxnMetaCodec.decode` 静默解码为合法零字段（严重违背 `ADR-0350`）。
5. **`TransactionMetadataService` 构造器 `opened.position(opened.size())` 静默丢数陷阱（`TransactionMetadataService.java:114`）**：
   - 存量构造器直接 `opened.position(opened.size())`。在预分配文件下，若崩溃重启时直接跳到物理 `size()`（如 `4 MiB`）继续追加，新写入将落在零尾之后，下次重启扫描到零尾即停——**静默丢失恢复后的全部新事务**！必须先定位精确 `logicalEnd`，所有写入均从 `logicalPos` 定位写入。
6. **预分配文件的 `ENOSPC` / `EIO` 回滚边界（`RegionCommitLog.java:265-267`，`TransactionMetadataService.java:525-531`）**：
   - 原 `catch (IOException)` 直接 `truncate(prevPos)`。预分配模式下：`ENOSPC` 发生在 `ensureCapacity()` 扩容清零阶段，失败时须回退至 `prevAllocatedSize`（不得破坏既有已提交数据与 `logicalPos`）；若在已预分配区内遭遇 `EIO`/`EROFS` 写入失败，须对 `[prevPos, prevPos + written)` 清零或截断至 `prevPos` 并同步收缩 `allocatedSize`，保证崩溃重启零半帧复活。
7. **`ConflictDetector` 隐藏 O(V) 拷贝与 `BatchGcExecutor` / `PersistentMvccIndex` 升序契约**：
   - `ConflictDetector.checkWriteConflict`（`ConflictDetector.java:10`）每次 2PC prewrite 调用 `engine.versions(key)` 触发 `List.copyOf()` 全链复制；改为 O(1) `engine.latestVisibleCommitTs(key) > startTS` 可顺手消除 2PC prewrite 的 O(V) 分配。
   - `versions(key)` 与 `versionGroups()` 对外仍须保持 `commitTS` 升序（同 `commitTS` 按插入先后稳定排序），以 100% 兼容 `PersistentMvccIndex`、`MvccCompactor` 与 40+ 存量单测；`BatchGcExecutor` 可新增零列表物化直扫链接口消除 GC 规划期 per-key 分配。
8. **`RegionCommitLog` 仍持有 `synchronized` 监视器跨磁盘 I/O（`RegionCommitLog.java:93, 179, 222`）**：
   - 与 Wave 10E 已迁至 `ReentrantLock + Condition` 的 `TransactionMetadataService` 不同，`RegionCommitLog` 仍使用 `synchronized (commitQueueLock)` 与 `synchronized void flushCommitBatchLocked(...)`，且每条记录在 `encodeRecordPayload()` 额外分配 `ByteArrayOutputStream` 与 `new CRC32()`。迁移至 `ReentrantLock + Condition` 并直接向复用 `batchBuffer` 编码可彻底杜绝未来虚拟线程钉死并再降分配。

---

## 2. Design Options & Trade-offs

### 决策 1：`MvccStorageEngine` O(1) 版本链数据结构与并发 GC 安全模型

| 选项 | 方案说明 | 复杂度 | 并发/一致性风险 | 预期收益 | 兼容性 |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **选项 1（推荐）** | **不可变头插降序单链表 `VersionNode(final MvccEntry entry, final VersionNode next, final int length)`** + `ConcurrentHashMap<ByteKey, VersionNode>` 按桶 `compute`/`computeIfPresent` 写入 + 无锁只读 + `BatchGcExecutor` 直扫链表 + O(1) `ConflictDetector` + 一键回退开关（`linked` / `copy-on-write`） | 低–中 | **极低**（`final` 字段安全发布 + 桶锁串行改写 + 结构共享不可变链） | `appendSorted` 分配 **`-90%+`**，热键写 O(1)（24B/写），最新读/近期快照读 O(1)，GC 规划单版本 O(1) 跳过 | **100%**（`versions`/`versionGroups` 升序与同 TS 语义完全一致） |
| 选项 2 | 每键可变 `ArrayDeque`/环形数组 + 细粒度 `StampedLock` / `ReadWriteLock` | 中–高 | 中（读路径需加锁或乐观读重试；GC 与读锁顺序易踩死锁或饿死） | 写接近 O(1)，但每键需额外锁对象（+40–64B/键） | 高 |
| 选项 3 | 无锁 CAS `AtomicReference<VersionNode>`（Treiber 风格） | 高 | 高（高争用热键 CAS 自旋风暴；与并发 `BatchGcExecutor` 删除旧尾存在 ABA/丢失新写风险） | 无桶锁，但热键争用期分配反增 | 中 |

**推荐理由**：选项 1 借助 JVM JLS §17.5 `final` 字段安全发布保证，读路径（`latestValue`、`latestVisibleCommitTs`、`read`、`scan`、`SnapshotReader`）**100% 无锁且永不撕裂**；写与 GC 复用 `ConcurrentHashMap` 原生按桶锁原子切换不可变链头，无 CAS 自旋风暴且无新锁层级；`int length` 恰好落入 JDK 25 24 字节对象对齐填充位（0 额外堆开销），令 `versionCount()` 保持 `O(keys)`。

### 决策 2：`RegionCommitLog` 与 `txn-meta.log` 预分配定长段格式、零尾与 `CRC32C` 崩溃边界

| 选项 | 方案说明 | 复杂度 | 风险 | 预期收益 | 兼容性 |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **选项 1（推荐）** | **`RegionCommitLog` 原地兼容 `TKCL v1`**（`[4B len][4B crc32][payload]` + 预分配零尾识别 + `rotateAndSeal`/`close`/崩溃重启 `open()` 精确截断至 `logicalEnd`，S3 归档 0 尾零、逐帧 CRC32 保持 100% Fail-Closed）；**`txn-meta.log` 升级自描述 `TKML v2`**（8B 头 `MAGIC=0x544B4D4C + VER=2` + 硬件 `CRC32C` 帧 `[4B len][4B crc32c][payload]` + 预分配零尾识别 + `close()` 精确截断；读取器自动识别存量 v1 裸格式并 100% 向前兼容） | 中 | **低**（零 S3 PITR 协议变更；`TKML` 魔数与 v1 长度域 `[1, 1<<20]` 数学不相交） | 消除 `RegionCommitLog` 与 `txn-meta.log` 每次 `fdatasync` 的 `ext4 jbd2` 元数据提交，双盘 `FileForce` 降 **`-25%–45%`** | **100%**（存量 `.clog`、S3 PITR 归档、存量 `txn-meta.log` v1 全部无损直读） |
| 选项 2 | `RegionCommitLog` 同步升级 `TKCL v2`（换 `CRC32C`）与 `txn-meta.log` 统一 v2 | 中–高 | 中（改动 S3 PITR 归档二进制格式，老版 `ClusterPitrRestorer` 无法读新段，且 `TKCL v1` 已有逐帧 CRC32 且非瓶颈） | 与选项 1 几乎相同 | 需跨版本 S3 PITR 协调 |
| 选项 3 | `txn-meta.log` 沿用 v1 无校验和直接预分配 | 低 | **高**（断电半写进预分配零尾无 CRC 保护，可能把 `0x00` 静默解码为非法事务状态，违背 `ADR-0350`） | 相同 | 100%，但存在静默损坏隐患 |

**推荐理由**：选项 1 在 **不改动任何 S3 PITR 外部归档格式（`TKCL v1` 比特级一致）** 的前提下，精准补齐了 `txn-meta.log` 缺失逐帧 `CRC32C` 的历史短板，彻底杜绝预分配零尾与断电半写混淆的静默损坏风险。

### 决策 3：预分配步长、默认开启策略与一键回退开关

| 选项 | 方案说明 | 复杂度 | 风险 | 预期收益 | 兼容性 |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **选项 1（推荐）** | **默认开启预分配 + 默认开启 `linked` 版本链**；采用 **延迟首次写触发 + 渐进定长步进（`256 KiB → 1 MiB → 4 MiB`，之后固定 `+4 MiB` 步进）** + 纯 Java NIO `FileChannel.write(buf, logicalPos)` + `force(false)`（按 [ADR-0393](ADR-0393-centralized-iouring-direct-wal.md) 实证，单活跃文件不强上 `O_DIRECT`）；提供两套独立回退开关（优先级 `显式编程构造 > CLI > -D > ENV > 默认值`） | 低 | **极低**（首个小单测仅 256 KiB、无写 0 字节；64 MiB 混沌盘单步仅占 6.5%；远端 26/26 CI 默认覆盖新路径） | 100% 释放稳态 `4 MiB` 预分配吞吐，同时单测与 PITR 1s 封口零膨胀 | **100%**（支持独立回退至变长追加与旧版 Copy-on-Write 版本链） |
| 选项 2 | 默认关闭（Opt-in）或固定单步 `16 MiB` / 引入 `O_DIRECT` | 中 | 中（Opt-in 导致 CI 不覆盖默认路径；16 MiB 拖慢 200+ 单测并威胁 64 MiB 混沌盘；单活跃文件 `O_DIRECT` 实证反慢于 NIO 预分配 `fdatasync`） | 低或负 | 高 |

**推荐理由**：选项 1 兼具三大优势：（1）0 写单测不创建预分配文件，小单测和低流量 PITR 1s 封口仅分配 `256 KiB`；（2）高吞吐压测/生产流量在 200 ms 内跃升至 `4 MiB` 步进（每 `4 MiB` 仅 1 次 `force(true)`，`< 0.01%` 元数据摊销）；（3）远端 26/26 CI（含 `block-device-chaos`、`jepsen-e2e`、`helm-cluster-pitr-kind-e2e`）默认直接实测新路径。

---

## 3. Detailed Design & Data/Wire Format

### 3.1 `MvccStorageEngine` O(1) 不可变版本链与并发安全证明

#### 3.1.1 数据结构与对象布局

```java
/** 不可变降序版本链表节点（head 为最新 commitTS；final 字段满足 JLS §17.5 安全发布）。 */
static final class VersionNode {
    final MvccEntry entry;
    final VersionNode next; // 更旧版本（commitTS <= entry.commitTS()）
    final int length;       // 自本节点至尾部的节点数（JDK 25 压缩指针下落入 24B 对齐缝，零额外堆开销）

    VersionNode(MvccEntry entry, VersionNode next) {
        this.entry = entry;
        this.next = next;
        this.length = (next == null) ? 1 : next.length + 1;
    }
}
```

- **存储形态**：`MvccStorageEngine` 内部按构造模式（默认 `VersionChainMode.LINKED`，可一键回退 `COPY_ON_WRITE`）持有：
  - `LINKED` 模式：`ConcurrentHashMap<ByteKey, VersionNode> linkedIndex`（核心热路径零数组复制）；
  - `COPY_ON_WRITE` 回退模式：保留原 `ConcurrentHashMap<ByteKey, List<MvccEntry>> legacyIndex` 路径。

#### 3.1.2 排序与同 `commitTS` 决胜等价性证明

原 `appendSorted` 维护 `commitTS` 升序列表并在尾部追加（TimSort 稳定排序）：当 `added.commitTS() == existing.commitTS()` 时，`added` 位于更靠后位置（被 `latestValue()` 与 `read()` 优先选中）。

在降序 `VersionNode` 链中：
1. **99.99% 单调写快路径**：若 `head == null || added.commitTS() >= head.entry.commitTS()` → 直接头插 `new VersionNode(added, head)`（**严格 O(1) 时间、1 次 24B 节点分配、0 数组复制**）。因 `added` 位于链头，`latestValue()`/`read()` 自链头向下扫描时优先命中 `added`，与原稳定升序语义 **100% 等价**。
2. **乱序恢复/回填路径（`added.commitTS() < head.entry.commitTS()`）**：沿链向下查找首个满足 `cur.entry.commitTS() <= added.commitTS()` 的位置，仅重建插入点之上的短前缀节点，下方不可变尾部 100% 结构共享；对相等 `commitTS` 仍将 `added` 置于已存在同 TS 节点之前，保持相同决胜语义。

#### 3.1.3 读路径 O(1) 加速与 `ConflictDetector` 顺手去拷贝

| 方法 | 行为与复杂度 | 并发安全性 |
| :--- | :--- | :--- |
| `latestValue(key)` | `linkedIndex.get(bk)` 后自 `head` 跳过 `WriteType.LOCK`，返回首个可见节点值（无锁 **O(1)**，1 次指针解引用） | `CHM.get` happens-before + `VersionNode` `final` 字段不可变，绝无撕裂 |
| `latestVisibleCommitTs(key)` | 自 `head` 返回首个 `entry.isVisible()` 的 `commitTS`（无锁 **O(1)**）；**`ConflictDetector.checkWriteConflict` 改为直接调用此方法**，消除 2PC prewrite 每次 `List.copyOf` | 同上 |
| `read(key, readTS)` | 自 `head` 向下遍历，**命中首个 `commitTS <= readTS && isVisible()` 立即短路返回**（近期快照 **O(1)**，原实现为从最旧版本 0..N 扫描） | 持有瞬时 `head` 引用等价于读取不可变持久化链表，即使并发写入或 GC 发布新链头，旧快照仍完全一致 |
| `scan(start, end, readTS)` | 遍历 `linkedIndex.entrySet()`，每键自 `head` 短路命中首个 `commitTS <= readTS && isVisible()` | 同上 |
| `versions(key)` / `versionGroups()` | 按 `head.length` 单次分配 `MvccEntry[len]` 逆序填满返回升序 `List.of(arr)`（兼容 `PersistentMvccIndex`、`MvccCompactor` 与全部单测） | 仅基于单次读取的不可变 `head` 快照构造，无 `CME` |
| `versionCount()` | 累加每个 `head.length`（**O(keys)**，免遍历全部历史版本） | 弱一致原子统计，与既有语义一致 |

#### 3.1.4 并发写、快照读与 `MvccGcManager` / `BatchGcExecutor` / `MvccCompactor` 交错安全边界

- **所有写与删均收敛在单桶锁内**：`putVersion`、`deleteVersion`、`deleteVersionGroups` 仅通过 `linkedIndex.compute` / `computeIfPresent` 在单键哈希桶内原子发布新链头，随后在桶锁外调用 `storage.removePhysical` / `storage.removeAll` 清理底层 `MemTable` 物理键（延续既有无锁外移策略，零锁顺序反转）。
- **`BatchGcExecutor` 零物化直扫规划（`MvccStorageEngine.planGc(SafePoint, GcConfig, ...)` 或包级回调）**：
  - 对每个键读取瞬时 `VersionNode head`：
    1. 若 `head == null || head.next == null` → **1 次判空 O(1) 跳过（零分配）**；
    2. 自 `head` 向下找到**第一个非 `WriteType.LOCK` 节点 `latestVisible`**（严格保留，守住 `Wave10AClusterHardeningTest.batchGcPreservesLatestCommittedUnderConcurrentLock`）；
    3. 仅检查 `latestVisible.next` 之后的更旧节点：满足 `writeType != LOCK && safePoint.canCollect(commitTS)` 者纳入 `doomed` 列表；
  - 进入 `deleteVersionGroups(planned)` 的 `linkedIndex.computeIfPresent(userKey, ...)` 后，**强制执行双重防御不变量**：
    - 仅移除 `commitTS ∈ doomed` **且 `writeType != LOCK` 且非当前链最新可见版本** 的节点（即便多个 `BatchGcExecutor` 线程或 `MvccGcManager` 并发交叉执行，也绝不可能误删任何键的最新可见提交版本！）；
    - 重建链时自最深被删节点之上的前缀重构，更深未删后缀 100% 结构共享；若链全空返回 `null` 摘除键。
- **`MvccGcManager`（存量扫描器）与 `MvccCompactor` 兼容**：
  - `MvccGcManager.gc()` 调用 `engine.deleteVersion(key, commitTS)` 与 `MvccCompactor.compact()` 内部调用 `BatchGcExecutor` + `PersistentMvccIndex.snapshot(engine)` 均 100% 无需改写外部行为；
  - 并发 `SnapshotReader` 读路径永不阻塞写与 GC，写与 GC 亦永不阻塞读，全链路 **0 `synchronized` 锁外 I/O、0 `VirtualThreadPinned`**。

---

### 3.2 `RegionCommitLog`（`TKCL v1`）与 `txn-meta.log`（`TKML v2`）预分配定长段设计

#### 3.2.1 通用预分配状态机（复用 `LogSegment` 实证机制，零新增第三方依赖）

共享轻量内部工具 `ClusterWalPreallocator`（包内静态零填充缓冲 `ZERO_CHUNK = ByteBuffer.allocateDirect(64 * 1024)` 只读切片，**绝不对外暴露 `DirectByteBuffer` 所有权**，100% 守住 `P0-10` 零 UAF；实写零块分配真实物理 extent，严禁仅靠 `truncate` 或末尾写 1 字节制造稀疏文件）：

- **渐进预分配策略（`ensureCapacity(FileChannel ch, long requiredEnd)`）**：
  - 惰性触发：打开/创建文件时不预分配（0 写文件保持 0B，兼容空日志单测）；首次写入时才按阶梯扩容：
    - `allocatedSize == 0` → `target = alignUp(max(256 KiB, requiredEnd), 4 KiB)`（受 `maxPreallocStepBytes` 约束，默认 `4 MiB`）；
    - `allocatedSize < 1 MiB` → `target = alignUp(max(1 MiB, requiredEnd), 4 KiB)`；
    - `allocatedSize < maxStep` → `target = alignUp(max(maxStep, requiredEnd), 4 KiB)`；
    - 之后每次空间不足固定递增 `maxStep`（默认 `+4 MiB`，且 `>= requiredEnd`）。
  - 扩容动作：从 `prevAllocated = allocatedSize` 写满 `ZERO_CHUNK` 至 `target`，紧接着执行 **`ch.force(true)`** 将真实数据块与 `inode.i_size` 一次性持久化到 `ext4`（杜绝稀疏洞与延迟分配）。
  - **`ENOSPC` / `EIO` Fail-Closed 回滚**：若写零或 `force(true)` 抛 `IOException`，立即尽力 `ch.truncate(prevAllocated)`（且不小于 `logicalPos`）、保持 `allocatedSize = prevAllocated` 与 `logicalPos` 不变，原样抛出 `IOException`。
- **稳态提交热路径（零 `i_size` 变更）**：
  - 当 `logicalPos + batchBytes <= allocatedSize` 时：使用定位写 `ch.write(buf, writePos)` 循环写完整个批缓冲，随后执行 **`ch.force(false)`（`fdatasync`）**；
  - 因 `logicalPos + batchBytes <= allocatedSize == inode.i_size`，Linux `ext4` **无需更新 `i_size`、无需提交 `jbd2` 元数据日志**，单次 `fdatasync` 仅刷脏数据页；
  - 写入/刷盘若失败（如 `EIO`/`EROFS`）：尽力对 `[prevPos, prevPos + written)` 覆写零字节（或 `truncate(prevPos)` 并同步回退 `allocatedSize = prevPos`）+ `force(false)`，不推进 `logicalPos` 与 `lastSeq`，严守 `ADR-0350` WAL-before-Apply。
- **封口 / 正常关闭精确截断**：
  - `RegionCommitLog.rotateAndSeal()`、`RegionCommitLog.close()`、`TransactionMetadataService.close()` 在关闭句柄前，若 `allocatedSize > logicalPos`，一律执行 **`ch.truncate(logicalPos)` + `ch.force(true)`**，释放多余预分配尾零并确保文件尺寸与逻辑字节数严格相等。

#### 3.2.2 `RegionCommitLog`（`TKCL v1` 100% 向前/向后兼容 + `ReentrantLock` 升级）

- **磁盘格式（0 变更，100% 保持 `TKCL v1`）**：
  ```text
  Header: [4B MAGIC=0x544B434C ("TKCL")][4B VER=1][8B segmentSeq][UTF regionId]
  Frame : [4B payloadLen (> 0)][4B crc32(payload)][payloadLen B payload]
  ...
  Active Preallocated Tail (仅崩溃未封口活跃段可能存在): [0x00 ... 0x00]
  ```
- **零尾识别与严格 Fail-Closed（`readSegment`）**：
  - 读取下一帧前记录精确 `logicalOffset`。
  - 物理 `EOFException`（读 `payloadLen` 处）→ 正常结束，返回 `(records, logicalOffset)`。
  - `payloadLen == 0`：
    - 扫描流中剩余全部字节；若 **100% 均为 `0x00`** → 判定为合法预分配零尾，干净结束并返回 `(records, logicalOffset)`；
    - 若在 `0x00` 之后发现**任意非零字节** → **立即 Fail-Closed 抛 `IOException("corrupted zero-length frame followed by non-zero trailing bytes")`**！
  - `payloadLen < 0 || payloadLen > MAX_FRAME_BYTES`、帧内 `EOFException`（物理截断）、`CRC32` 失配 → **100% 保持严格 Fail-Closed 抛 `IOException`**（保障 `ClusterPitrAdjudicationAndIdempotencyTest:375` 归档单字节篡改门禁不动摇）。
- **崩溃重启后旧段自动紧凑截断（阻断 S3 误传尾零）**：
  - `RegionCommitLog.open(dir, regionId)` 扫描既有 `seg-*.clog` 时，若发现某段满足 `Files.size(seg) > logicalEnd`（说明上次 `SIGKILL`/断电未及执行 `rotateAndSeal()`/`close()`，且零尾已通过全零校验）：
    - 当文件可写时，立即打开 `FileChannel` 执行 `truncate(logicalEnd)` + `force(true)` 将其规整为紧凑 `TKCL v1`（只读挂载遭遇 `AccessDeniedException`/`IOException` 时忽略截断仅只读重放，不影响 `ro` 故障测试）；
    - 由此保证随后 `RegionCommitLogArchiver.flushAndArchiveNow()` 通过 `listSealedFiles()` 补传至 S3 的段文件 **100% 零尾零、SHA-256 精确、旧版 `ClusterPitrRestorer` 亦可无损读取**。
- **同步与分配优化**：
  - 将 `RegionCommitLog` 的 `synchronized (commitQueueLock)` + `synchronized` 方法全量迁移为 **`ReentrantLock` + `Condition`**（`commitQueueLock` + `ioLock`，与 `TransactionMetadataService` 完全一致，消除任何虚拟线程钉死隐患）；
  - 在 `ioLock` 内复用单个 `CRC32` 实例并直接将帧头+载荷编码写入预分配复用 `batchBuffer`（消除每条 `CommitRecord` 的 `ByteArrayOutputStream` + `DataOutputStream` + `toByteArray()` + `new CRC32()` 分配）。

#### 3.2.3 `TransactionMetadataService` `txn-meta.log`（自描述 `TKML v2` CRC32C + 100% 兼容 v1）

- **磁盘格式（自描述双版本自动识别）**：
  - **存量 `v1`（只读向前兼容 + 原地续写兼容）**：
    ```text
    Frame: [4B payloadLen ∈ (0, 1<<20]][payloadLen B TxnMetaCodec payload]
    ```
  - **新版 `TKML v2`（默认对空文件/新文件启用，硬件加速 `java.util.zip.CRC32C`）**：
    ```text
    Header (8B): [4B MAGIC = 0x544B4D4C ("TKML")][4B VERSION = 2]
    Frame      : [4B payloadLen ∈ (0, 1<<20]][4B crc32c(payload)][payloadLen B payload]
    Active Preallocated Tail (仅未正常关闭崩溃时存在): [0x00 ... 0x00]
    ```
  - **数学无歧义判别**：合法 v1 首帧长度严格满足 `1 <= len <= 1,048,576 (0x00100000)`，而 `MAGIC = 0x544B4D4C = 1,414,221,132 >> 1<<20`，绝无碰撞可能！
- **恢复与定位状态机（`readLogWithMeta(Path)` + 构造器修正）**：
  - 文件不存在或长度 `== 0`：`format = (preallocateEnabled ? V2 : V1)`，`logicalPos = 0`，`allocatedSize = 0`（写首帧时惰性写 8B `TKML v2` 头 + 阶梯预分配）。
  - 文件首 4B `!= TKML_MAGIC`（存量 `v1`）：按 v1 帧解析直至物理 EOF 或半帧截断（完全保留 `Phase22DiskChaosTest:146` 与 `CoordinatorCrashRecoveryTest:173` 语义），定位精确 `logicalPos` 并保持 v1 格式续写（零跨格式混帧风险）。
  - 文件首 4B `== TKML_MAGIC`（`TKML v2`）：校验 `VERSION == 2`（未知版本直接 Fail-Closed 抛 `IOException`），逐帧校验 `CRC32C`：
    1. **物理 EOF / 帧内 `EOFException`（尾部物理半帧截断）**：容忍残尾（兼容 `Phase22DiskChaosTest` 截断尾测试），记录 `logicalPos = lastGoodOffset` 并在可写打开时 `truncate(logicalPos)`；
    2. **`payloadLen == 0`**：全扫剩余字节；若全 `0x00` 则为干净预分配零尾，定位 `logicalPos = lastGoodOffset`（**绝不跳至 `channel.size()`**，修复静默丢数陷阱！）；若其后存在非零字节则 **Fail-Closed 抛 `IOException`**；
    3. **`CRC32C` 失配（崩溃边界精确区分）**：
       - 若失配帧之后**仍有非零字节**（说明处于文件中段损坏，或已紧凑封口文件上的比特篡改）→ **严格 Fail-Closed 抛 `IOException("metadata log frame CRC32C mismatch")`**；
       - 若失配帧处于**已正常关闭的紧凑文件尾**（文件物理大小恰好等于该帧末尾，无预分配零尾）→ **严格 Fail-Closed 抛 `IOException`**（捕获真实磁盘比特翻转，绝不静默丢弃已提交决策）；
       - 仅当文件处于**未封口预分配崩溃态**（`fileSize > frameEnd` 且该帧后至文件尾**全部为 `0x00` 预分配填充**，且 `payloadLen` 或帧尾被零页撕裂）时，按 `ADR-0350` 未确认落盘半写语义截断回退至 `lastGoodOffset` 并记录 `WARN` 日志（待确认：若 Tech Lead 偏好对所有 CRC32C 失配一律 Fail-Closed，可在拍板时选定严格模式，见第 6 节讨论项）。
  - **直接构造器安全兜底**：`new TransactionMetadataService(proposer, logPath, ...)` 打开非空既有文件时，同样通过轻量定位扫描确定 `logicalPos` 与 `format`（若通过 `recover()` 调用则直接传入扫描结果免二次读盘），**彻底根除 `opened.position(opened.size())` 写进零尾后的隐患**。

### 3.3 全局架构红线合规核验

| 红线维度 | 核验结论 |
| :--- | :--- |
| **一致性与持久性（`ADR-0350` / `ADR-0386` / `ADR-0387`）** | 严格 WAL-before-Apply；`block-device-chaos` 64 MiB 双盘 `disk-full`/`readonly` Fail-Closed 不变；`TKCL v1` 与 S3 PITR 字节级兼容；Dekker 栅栏与 Safe-TS 快照逻辑零改动 |
| **零新第三方依赖** | 100% 纯 JDK 25 标准库（`java.util.zip.CRC32C`、`FileChannel`、`ReentrantLock`） |
| **`P0-10` 零堆外 UAF & 虚拟线程零钉死** | `ZERO_CHUNK` 为只读内部切片永不逃逸；`RegionCommitLog` 与 `TransactionMetadataService` 全链路 `ReentrantLock + Condition`，0 `synchronized` 跨 I/O，`VirtualThreadPinned = 0` |
| **静态与覆盖门禁** | `SpotBugs High = 0`、Trivy 0-CVE、`kernel-coverage-gate` 无死代码残留 |

---

## 4. Kill Switch & Rollback Plan

新增两套完全独立、细粒度的运行时回退开关，覆写优先级严格对齐 Wave 10D/10E：
**`显式编程构造参数（单测用） > CLI 选项 > JVM -D 系统属性 > 环境变量 > 默认值`**；任何非法配置值均 **Fail-Closed 抛 `IllegalArgumentException`**。

| 能力维度 | CLI 选项 | JVM `-D` 属性 | 环境变量 | 默认值 | 回退值与行为 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **集群 WAL 预分配（`RegionCommitLog` & `txn-meta.log`）** | `--cluster-wal-preallocate=true\|false` | `-Dtieringkv.cluster.wal.preallocate` | `TIERING_CLUSTER_WAL_PREALLOCATE` | `true` | `false`：回退至原变长追加写（`RegionCommitLog` 写紧致 `TKCL v1`，`txn-meta.log` 写紧凑 `v1`），读取器依然 100% 兼容已生成的 `TKML v2` 与预分配段 |
| **集群 WAL 最大预分配步长** | `--cluster-wal-prealloc-bytes=<bytes>` | `-Dtieringkv.cluster.wal.prealloc-bytes` | `TIERING_CLUSTER_WAL_PREALLOC_BYTES` | `4194304` (`4 MiB`) | 合法区间 `[65536, 67108864]`（`64 KiB – 64 MiB`，4 KiB 对齐）；调低可进一步压缩极小磁盘环境占用 |
| **MVCC 版本链实现** | `--mvcc-version-chain=linked\|copy-on-write` | `-Dtieringkv.mvcc.version-chain` | `TIERING_MVCC_VERSION_CHAIN` | `linked` | `copy-on-write`：立即回退至原 `ArrayList` 不可变快照列表实现，零数据结构变更风险 |

- **在线降级安全性**：
  - 关闭预分配后重启，读取器无缝解析存量 `TKML v2` 与 `TKCL v1`，已紧凑截断文件与旧版本二进制 100% 互通；
  - 切换 `mvcc-version-chain=copy-on-write` 仅影响内存索引形态，不涉及任何磁盘/网络协议格式，重启即时生效。

---

## 5. Falsification Test Plan

新增专项证伪测试类 **`Wave11BMvccAndPreallocatedWalFalsificationTest`**（归属 `tiering-cluster`），先验攻破全部高危边界：

1. **MVCC O(1) 版本链并发与语义证伪**：
   - **双模式语义等价证伪**：随机乱序插入 + 相等 `commitTS` 决胜 + `LOCK`/`PUT`/`DELETE` 混合 + `deleteVersion` + `deleteVersionGroups` + `read(readTS)` + `scan()` + `versions()` + `versionGroups()`，逐操作比对 `linked` 与 `copy-on-write` 输出 **100% 比特级一致**；
   - **高争用并发写 + 快照读 + `BatchGcExecutor` + `MvccGcManager` + `MvccCompactor` + 并发 `LOCK` 压测**：16 写线程高频覆写 32 个热键（含活跃 `LOCK`）+ 8 线程并发 `SnapshotReader`（锚定旧 `safePoint` 快照）+ 后台 `BatchGcExecutor`（4 worker）与 `MvccCompactor` 连续执行 50 轮，断言：零异常、旧快照值 100% 不漂移、活跃 `LOCK` 下最新已提交版本绝不误删、最终 `latestValue` 与最大 `commitTS` 精确一致；
   - **`ConflictDetector` O(1) 校验与 `LOCK` 不可见性**：验证 `LOCK` 版本不误触发写写冲突，更大 `commitTS` 的 `PUT`/`DELETE` 精确抛 `WriteConflictException`。
2. **`RegionCommitLog` 预分配、零尾与 S3 PITR 兼容证伪**：
   - **存量变长 `TKCL v1` 黄金文件向前兼容**：构造旧格式紧凑 `TKCL v1` 文件，验证 `open()` / `readSegment()` / `replayAfter()` / `inspectSegment()` 100% 通过；
   - **预分配 `SIGKILL` 模拟（跳过 `close()`/`rotateAndSeal()` 直接落盘尾零）**：保留物理 `4 MiB` 零尾重启 `RegionCommitLog.open()`，验证（a）成功恢复全部已提交记录，（b）`open()` 自动将该崩溃段紧凑截断至精确 `logicalEnd`（零尾零），（c）随后 `RegionCommitLogArchiver.flushAndArchiveNow()` 上传至本地 `ArchiveStore` 的文件大小严格等于紧凑字节数且 `ClusterPitrRestorer` 恢复 100% 正确；
   - **零尾后非零损坏 Fail-Closed**：在合法零尾后写入 1 字节 `0x01`，断言 `readSegment()` 必抛 `IOException`；
   - **紧凑封口尾字节单比特翻转 Fail-Closed**：断言 `readSegment()` 必抛 CRC32 `IOException`；
   - **`ENOSPC` / `EROFS` 写入失败回滚**：构造只读/受限通道或满盘模拟，验证写入失败后 `lastSeq` 不推进、无半帧残留、文件可继续正确重放既有提交。
3. **`txn-meta.log`（`TKML v2`）预分配、CRC32C 与崩溃边界证伪**：
   - **存量 v1 无头无 CRC 文件向前兼容**：手工写入经典 `[4B len][payload]` 文件（含合法记录 + 尾部截断半帧），验证 `TransactionMetadataService.recover()` 无损恢复且续写不破坏原格式；
   - **预分配重启续写定位证伪（防 `position(size())` 静默丢数）**：写 10 笔事务后模拟崩溃（未调 `close()`，文件保留 256 KiB 尾零）→ `recover()` 恢复 10 笔 → 再写 10 笔新事务 → 再次 `recover()`，**严格断言恢复全部 20 笔**（若写进了零尾之后，第 2 次恢复将丢失后 10 笔！）；
   - **正常 `close()` 精确截断 + 尾部半帧容忍**：验证 `close()` 后物理文件大小 `== logicalPos`（0 尾零），再追加 `{0, 0, 0, 9, 1}` 后 `recover()` 兼容通过；
   - **`CRC32C` 损坏与零尾非零 Fail-Closed**：（a）紧凑文件单比特翻转必抛 `IOException`；（b）文件中段单比特翻转必抛 `IOException`；（c）预分配零尾后插入非零字节必抛 `IOException`；（d）未封口预分配前沿半写撕裂帧按拍板策略验证确定性行为；
   - **WAL-before-Apply 磁盘故障零幽灵状态**：验证 `applyLocal` / `applyLocalCommitBatch` / `queryOrAbortUnknownLocal` 写盘失败时内存状态零污染。
4. **回退开关优先级与虚拟线程零钉死证伪**：
   - 验证 `显式构造 > CLI > -D > ENV > 默认值` 三级优先级及非法值 Fail-Closed 抛 `IllegalArgumentException`；
   - 验证 16 虚拟线程并发调用 `RegionCommitLog.appendCommitted` 与 `TransactionMetadataService.applyLocal` 全程无 `synchronized` 监视器阻塞。

---

## 6. Quantified Go/No-Go Gate & Validation Commands

### 6.1 量化验收门禁（WSL2 原生 `ext4` 3 轮交替 A/B + 4-JVM JDK 25 JFR）

对照基线 `A = develop @ a47bf93d` vs 候选 `B = Wave 11B`，按 `wsl-ab-jfr-bench` 执行 `A1 → B1 → A2 → B2 → A3 → B3` 3 轮交替测试：

| 指标 | 基线（`develop @ a47bf93d`） | Wave 11B Go 门禁 |
| :--- | :---: | :---: |
| **`CL_SET_1R (c=16)` / `(c=64)` 吞吐** | `4,989` / `14,466 ops/s` | **`+20%` 以上**（或双侧 `FileForce` avg 降 **`-25%+`**） |
| **`CL_MSET_2PC (c=16)` / `(c=64)` 吞吐** | `1,636` / `4,847 ops/s` | **`+20%` 以上**，P50 降 **`-15%+`** |
| **`cl-p1` JFR 版本链写分配（原 `appendSorted`）** | `483.48 MB`（`31.2%`） | **`-75%+`**（`< 120 MB`） |
| **`cl-p1` JFR GC 总耗时** | `816.6 ms` | **`-35%+`** |
| **`CL_GET (c=64, P=8)` / `(c=16, P=1)`** | `344.7K` / `55.0K ops/s` | **零回退**（`>= 97%` 基线） |
| **正确性与稳定性门禁** | `err=0`, `Pinned=0`, `SpotBugs=0` | 6 轮全 **`errors = 0`**、`log_errors = 0`、`VirtualThreadPinned (>= 20 ms) = 0`、`SpotBugs High = 0` |
| **远端 Linux CI** | `26/26` 全绿 | **`26/26` 全绿**（重点 `block-device-chaos`、`jepsen-e2e`、`helm-cluster-pitr-kind-e2e`、`spotbugs-high`、`kernel-coverage-gate`） |

### 6.2 验收命令清单

```bash
# 1. 本地 WSL2 原生 ext4（OpenJDK 25）单测与 SpotBugs High 检查
mvn -B -pl tiering-cluster -Dsurefire.excludedGroups=benchmark test spotbugs:check

# 2. 全核心模块回归核验
mvn -B -pl tiering-protocol,tiering-storage,tiering-server,tiering-cluster \
  -Dsurefire.excludedGroups=benchmark test spotbugs:check

# 3. 3 轮交替 A/B + 4-JVM JDK 25 JFR（按 wsl-ab-jfr-bench 规程运行，归档至 docs/benchmark/v7.2.0-wave11b-report.md）
# 4. 合并 develop 后监控远端 Linux CI 26/26 全绿
```

### 6.3 拟定原子提交序列（分支 `feat/v7.2-wave11b-mvcc-version-chain-and-prealloc-wal`）

1. **`perf(mvcc): replace Copy-on-Write version list with O(1) immutable linked chain and O(1) ConflictDetector`**
   - `MvccStorageEngine` 不可变降序 `VersionNode` 链 + 一键回退开关 + `BatchGcExecutor` 零物化直扫规划 + `ConflictDetector` O(1) 冲突校验。
2. **`perf(cluster): preallocate fixed-size segments and migrate RegionCommitLog to ReentrantLock`**
   - `ClusterWalPreallocator` 公共渐进预分配与零尾扫描工具 + `RegionCommitLog` 预分配、`TKCL v1` 零尾识别与崩溃自动截断、`rotateAndSeal()`/`close()` 精确截断、`ReentrantLock` + 直写 `batchBuffer` 编码 + `ParticipantRuntime` CLI/ENV 开关接入。
3. **`perf(cluster): upgrade txn-meta.log to self-describing TKML v2 with CRC32C and preallocated segments`**
   - `TransactionMetadataService` `TKML v2` 硬件 `CRC32C` 帧 + 存量 v1 100% 兼容 + `logicalPos` 精确定位（根除 `position(size())` 陷阱）+ `close()` 精确截断 + `MetadataRuntime` CLI/ENV 开关接入。
4. **`test(cluster): add Wave 11B falsification suite for O(1) MVCC concurrency and preallocated WAL crash boundaries`**
   - 新增 `Wave11BMvccAndPreallocatedWalFalsificationTest` 覆盖第 5 节全部证伪用例并跑通全量测试 + `SpotBugs High = 0`。
5. **`docs(benchmark): record Wave 11B 3-round A/B and 4-JVM JFR verification report`**
   - 归档 `docs/benchmark/v7.2.0-wave11b-report.md` 并更新 `ADR-0400` 状态为 `Accepted`（若首轮 JFR 暴露新瓶颈，先在同分支闭环调优后再补终轮报告）。

---

## 7. Tech Lead 评审拍板与 3 条实现红线（已锁定：`1 / 1(A) / 1`）

1. **三项权衡拍板**：
   - **决策 1 → 选项 1**：不可变头插降序单链表 `VersionNode` + `ConcurrentHashMap.compute` 单桶锁写 + 100% 无锁读 + `BatchGcExecutor` 直扫 + O(1) `ConflictDetector` + `copy-on-write` 一键回退开关；
   - **决策 2 → 选项 1 + 细节点 A**：`RegionCommitLog` 原地保持 `TKCL v1`（零尾校验 + 封口/关闭/崩溃重开紧凑截断，S3 PITR 100% 兼容）；`txn-meta.log` 升级自描述 `TKML v2`（8B 魔数 + 硬件 `CRC32C`，100% 向前兼容 v1）；紧凑文件、文件中段、零尾后非零字节一律严格 Fail-Closed 抛 `IOException`，仅未封口预分配崩溃态且失配帧后至文件尾全为 `0x00` 时截断回退至 `lastGoodOffset` 并打 `WARN` 自愈；
   - **决策 3 → 选项 1**：默认开启渐进预分配（`256 KiB → 1 MiB → 4 MiB`）与 `linked` 版本链，保留双独立回退开关（优先级 `显式构造 > CLI > -D > ENV > 默认`）。
2. **补充 3 条实现红线**：
   - **红线 1（实写零块分配物理 Extent，严禁稀疏文件）**：`ensureCapacity()` 扩容必须以复用 64 KiB Direct 零缓冲实际填满扩容区间，随后单次 `force(true)` 固化 `i_size` 与物理 extent；遇 `ENOSPC` 立即 `truncate(prevAllocatedSize)` 回退并抛异常；
   - **红线 2（`VersionNode` 乱序保序与纯迭代遍历）**：`commitTs >= head.commitTs` 走 O(1) 头插，乱序 `commitTs < head.commitTs` 以不可变前缀拷贝插到正确降序位置（同 `commitTs` 决胜语义 100% 等价）；全部遍历统一使用 `while` 迭代，禁止递归防深链栈溢出；
   - **红线 3（`TKML v2` 崩溃边界与 `RegionCommitLog` 零钉死证伪）**：证伪测试显式覆盖未封口前沿半写自愈、中段/零尾后非零/紧凑文件 Fail-Closed、重启续写定位至 `logicalEnd`、以及 4-JVM JFR 下 `VirtualThreadPinned = 0`。
3. **Round 2 JFR 闭环补充（`bb37bf37`）**：
   - 首轮 4-JVM JFR 暴露 `MvccStorageEngine.removeByCommitTs` 未利用降序单调性提前终止（占 `cl-p1` `11.8%` / `cl-p2` `18.5%` CPU）及热路径 `ByteKey.<init>` / `MvccEntry.value` 冗余数组克隆；
   - 第 2 轮落地 `removeByCommitTs` O(1) 链头弹出 + 降序 `< commitTS` 早停、`removeDoomedLinked` `minDoomedTs` 早停、包内零克隆瞬时查找键 `ByteKey.lookup` / `wrapOwned`（公开构造与 `key()` 保持严格防御性克隆）及仅限 RPC 编码路径使用的 `latestValueReadOnly()`，将 `cl-p1` 版本链写分配压降 **`-97.1%`**（`697.10 → 19.97 MB`）、`CL_MSET_2PC (c=16)` 推升至 **`4,513.9 ops/s`（`2.56×`，P50 `-62.3%`）**、`CL_SET_1R (c=16)` 推升至 **`10,899.4 ops/s`（`1.99×`，P50 `-49.9%`）**。
