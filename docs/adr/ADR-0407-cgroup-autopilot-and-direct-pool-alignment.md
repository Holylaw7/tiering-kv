# ADR-0407: Innovation A — cgroup v2/v1 Autopilot 内存自感知与 `DirectBufferPool` 4 KiB 槽位对齐优化（`v7.3.2`）

- **状态**：Proposed（只读源码实勘完毕，等待审阅确认架构权衡项与授权清单并回复 `GO` 后切分支开工）
- **日期**：2026-12-21
- **目标版本**：`v7.3.2`（Innovation A — Route 3 零配置容器自驱 + `BlockCache` 堆外槽位密度翻倍）
- **基线提交**：`develop @ 1f0d25ba`（Stage 3.5 `v7.3.1 / ADR-0406` 已 `--no-ff` 合入，远端 GitHub Actions **26/26 一次全绿**）
- **规划实施分支**：`feat/v7.3.2-cgroup-autopilot-and-direct-pool-alignment`
- **关联决策**：
  - [ADR-0396](ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md)（Wave 10C `DirectBufferPool` 4K/8K/16K/64K/256K 大小类与堆外池契约）
  - [ADR-0397](ADR-0397-blocked-bloom-footer-v2-block-v2-lz4-and-blockcache-rwlock.md)（Block v2 LZ4、16 分片 S3-FIFO `BlockCache`、`P0-10` 零堆外 UAF）
  - [ADR-0405](ADR-0405-low-footprint-cold-io-and-adaptive-compaction.md)（Stage 3 `pread` + FFM `posix_fadvise` + 有界 `BlockCache` + `--profile=compact`）
  - [ADR-0406](ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md)（Stage 3.5 `ColdReadDoorkeeper`、S3-FIFO 字节隔离、`ColdFadviseExecutor` 与原生开放定址 `BlockCache`）
  - [product-positioning-and-evolution-strategy.md](../planning/product-positioning-and-evolution-strategy.md)（产品定位与演进战略：将“零调优塞进 `512Mi / 1Gi / 2Gi` 容器”做成第一护城河）

---

## 1. Context & Source Reconnaissance（只读源码实勘证据）

### 1.1 问题一：`DirectBufferPool` 粗粒度幂次槽位导致 `2 KiB / 4 KiB` 业务块浪费 ~49% `BlockCache` 有效容量

Stage 3.5 云端复赛揭示了一个极高 ROI 的内存效率瓶颈：在 `1C1G` 战场 A（`4 KiB` 不可压缩值）与 `2C2G` 战场 B2（`2 KiB` 不可压缩值）中，`BlockCache` 即使已完全修复 12.5% 自锁死锁并解锁 `32 MiB` 完整预算，实存有效热数据仍仅约 **`16 MiB`**（命中仅覆盖热点集约一半），根因经源码实勘精确锁定在三处：

1. **`DirectBufferPool.SIZE_CLASSES` 缺乏 2^k 头部余量档位**（[DirectBufferPool.java:19-20,75-81,106-113](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/memory/DirectBufferPool.java#L19-L20)）：
   - 现状 `SIZE_CLASSES = {4096, 8192, 16_384, 65_536, 262_144}`，各桶 `MAX_PER_BUCKET = 64`（仅闲置池理论上限即达 `21.75 MiB`，且无释放闲置池的 `trimIdle()` 入口）。
   - 结合 [SSTableWriter.java:153-176](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/SSTableWriter.java#L153-L176)（默认 `blockTargetBytes = 4096`）与 [Block.java:31,121-123,213-234](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/Block.java#L121-L123)（`HEADER_SIZE_V2 = 23 B` + Restart 尾 `>= 8 B`）：
     - **`4 KiB` 值场景（战场 A）**：单条 KV 编入 Block v2 后总长 `23 + (1+1+2+16+1+9+2+4096) + 8 ≈ 4,158 B`，仅超出 `4,096 B` **`62 字节`**！`DirectBufferPool.alignedSize(4158)` 直接跳至 **`8,192 B`**，每块白白浪费 **`4,034 B`（`49.2%` 内部碎片）**，`32 MiB` 仅能存 `4,096` 块（`16.0 MiB` 净数据）。
     - **`2 KiB` 值场景（战场 B2）**：第 1 条约 `2,110 B <= 4,096 B` 留缓冲；第 2 条累计 `4,180 B > 4,096 B` 触发 `SSTableWriter.java:162` 先刷出单条 **`2,110 B`** 块！该块落入 **`4,096 B`** 桶，每块浪费 **`1,986 B`（`48.5%` 内部碎片）**，`32 MiB` 仅能存 `8,192` 块（`16.0 MiB` 净数据，仅覆盖 B2 `30 MiB` 热集的 `53%`）。
     - **`8 KiB` / `16 KiB` 值场景**：单块约 `8,254 B -> 16,384 B`（浪费 `49.6%`）、`16,446 B -> 65,536 B`（浪费 **`74.9%`**）；存量 `4,113 B` v1 块亦落入 `8,192 B`（浪费 `49.8%`）。
2. **隐藏连带卡点：`CachePolicy.ofBytes(maxBytes)` 按 `4096 B` 固定除数推导条目上限**（[CachePolicy.java:30-45](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/cache/block/CachePolicy.java#L30-L45)）：
   - 现状 `derivedEntries = maxBytes / 4096L`（`32 MiB -> 8,192` 条目）。当 `2 KiB` 块经细粒度对齐进入 `2,304 B` 桶后，`32 MiB` 本可装下 **`14,563` 块（`28.4 MiB` 净热数据）**，但若不修正除数，条目数仍会被 `8,192` 提前截断在 `~18 MiB`！
3. **`BlockCache.java` 仅支持静态固定字节预算**（[BlockCache.java:273-275,303-317,469-475](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/cache/block/BlockCache.java#L303-L317)）：
   - `S3FifoShard` 的 `maxBytes / smallMaxBytes / mainMaxBytes` 均为 `final`，运行期 Autopilot 无法在容器高水位时动态收缩 `BlockCache` 软预算并安全归还堆外内存。

### 1.2 问题二：小容器与多规格云主机仍需人工调参，缺乏 cgroup 内存自感知与 OOM 防线

1. **JVM 启动器静态 `-Xmx512m` 无法在 `512 MiB` 容器零调优存活**（[deploy/Dockerfile:44](file:///e:/学习/Mini-redis项目/tiering-kv/deploy/Dockerfile#L44)、[scripts/tiering-kv.sh:26-42](file:///e:/学习/Mini-redis项目/tiering-kv/scripts/tiering-kv.sh#L26-L42)）：
   - 当前 `compact` 预设写死 `-Xmx512m`：在 `512 MiB` Pod/容器下堆 + JVM 固有非堆税（`~140–150 MiB`）+ `BlockCache`（`32 MiB`）极易触发 Linux OOM Killer；而在 `2 GiB / 4 GiB` 容器下又无法自动利用充裕内存扩容热层与 `BlockCache`。
2. **Java 层缺少 cgroup v2/v1 探测器与配置显式覆写追踪**（[TieringConfig.java:635-1005](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/config/TieringConfig.java#L635-L1005)、[Main.java:105-238](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/Main.java#L105-L238)）：
   - `TieringConfig.load()` 合并 YAML 与 Profile 后即丢弃“某字段是否由 YAML 显式配置”的元信息，无法精确落地 `CLI > -D > ENV > YAML 显式项 > Autopilot > Profile 默认` 7 级优先级；
   - `Main.java` 启动时完全不感知 Linux cgroup `memory.max` / `memory.high`（尤其在宿主机 `systemd-run --scope -p MemoryMax=1G` 下需通过 `/proc/self/cgroup` 定位层级目录并沿祖先链取最小限额，而非只读根 `/sys/fs/cgroup/memory.max`！）。
3. **运行期缺少基于真实容器 Working Set 的闭环反压**（[MemoryManager.java:176-189](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/memory/MemoryManager.java#L176-L189)、[BackPressureController.java:30-76](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/tiering/BackPressureController.java#L30-L76)、[TieringController.java:111-116,228-237](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/tiering/TieringController.java#L228-L237)）：
   - 现有 `MemoryManager` 仅监测逻辑 `usedBytes` 与 Old Gen 堆压力，对进程真实容器内存账（堆外 `DirectBuffer` + Netty 池 + Metaspace/CodeCache + glibc Arena + OS 页缓存 `file`）处于盲区；
   - 相比 `/proc/self/status VmRSS`（会被 JDK 25 ZGC 多重虚拟映射虚高 2–3×），Linux cgroup v2 的 `memory.current` 与 `working_set = max(0, memory.current - inactive_file)` 才是内核 OOM Killer 真实裁决口径。
4. **可观测性尚未暴露 cgroup 与 Autopilot 状态**（[ServerInfoProvider.java:231-250](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/observability/ServerInfoProvider.java#L231-L250)、[ManagementHttpServer.java:136-273](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/observability/ManagementHttpServer.java#L136-L273)）。

---

## 2. Architecture & Design（架构与工程设计）

### 2.1 目标一：`DirectBufferPool` 细粒度 16 档槽位对齐 + `CachePolicy` 解锁 + `BlockCache` 动态软预算

#### (a) 细粒度 `SIZE_CLASSES` 与分桶闲置上限（100% 磁盘格式兼容、零 UAF、零锁模型改动）
- 在 [DirectBufferPool.java](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/memory/DirectBufferPool.java) 中将粗粒度 5 档升级为 **jemalloc 风格 16 档（含 `1.125 × 2^k` 块头余量档位）**：
  ```java
  public static final int[] SIZE_CLASSES = {
      1024, 2048, 2304, 3072,
      4096, 4608, 6144, 8192,
      9216, 12_288, 16_384, 18_432,
      32_768, 65_536, 131_072, 262_144
  };
  private static final int[] MAX_PER_BUCKET = {
      64, 64, 64, 64,
      64, 64, 32, 32,
      32, 16, 16, 16,
      8,  8,  4,  4
  };
  ```
- **收益精确核算**：
  | 典型负载块 | 块实际字节 | 旧槽位 & 浪费率 | 新槽位 & 浪费率 | 同字节 `BlockCache` 有效热块增益 |
  | :--- | :---: | :---: | :---: | :---: |
  | 小 KV 紧装块（64B 值） | `~4,060 B` | `4,096 B`（`0.9%`） | `4,096 B`（`0.9%`） | 保持 Wave 10C 零浪费 |
  | **`2 KiB` 值（战场 B2）** | `~2,110 B` | `4,096 B`（**`48.5%`**） | **`2,304 B`（`8.4%`）** | **`+77.8%`**（`32 MiB`: `8,192 -> 14,563` 块 = `28.4 MiB` 净数据） |
  | **`4 KiB` 值（战场 A）** | `~4,158 B` | `8,192 B`（**`49.2%`**） | **`4,608 B`（`9.8%`）** | **`+77.8%`**（`32 MiB`: `4,096 -> 7,281` 块 = `28.4 MiB` 净数据） |
  | 存量 `4,113 B` v1 旧块 | `4,113 B` | `8,192 B`（`49.8%`） | **`4,608 B`（`10.7%`）** | **`+77.8%`**（较旧版再省 `43.7%` 堆外内存） |
  | `8 KiB` / `16 KiB` 值 | `~8,254 B` / `~16,446 B` | `16K` (`49.6%`) / `64K` (`74.9%`) | **`9,216 B` (`10.4%`) / `18,432 B` (`10.8%`)** | **`+77.8%` / `+255.6%`** |
  | 闲置池理论总上限 | — | `21.75 MiB`（`64 × 256K` 等） | **`4.06 MiB`**（分级上限） | 闲置堆外峰值再省 **`-17.7 MiB`** |
- **`bucketIndex` / `exactBucketIndex`**：16 项有序数组走 4 步二分（`< 5 ns`），保留 `exactBucketIndex` 严格等容回收契约（杜绝非标准小缓冲污染大桶）。
- **新增 `DirectBufferPool.trimIdle()` 与 `MemoryPool.trimIdle()`**：在 Autopilot `ELEVATED / HIGH / CRITICAL` 压力态一键排空各桶闲置 `DirectByteBuffer` 交由 Cleaner 回收至 OS，且绝不触碰在用块、`AllocationTracker` 记账 100% 自洽。

#### (b) `CachePolicy.ofBytes` 除数对齐 & `BlockCache` 动态软预算收缩
- **[CachePolicy.java:30-45](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/cache/block/CachePolicy.java#L30-L45)**：`ofBytes(maxBytes)` 与 `of(minCapacity, maxBytes)` 的条目派生除数由 `4096L` 调整为 `2048L`（`32 MiB -> 16,384` 条目上限），确保 `2,304 B` 桶的 `2 KiB` 热块可以完整吃满 `32 MiB` 字节配额而不会被 `8,192` 条目数提前截断；`BlockCache.computeShardCount` 保持以 `4096L`（或 `8192L`）下界保守分片，避免小缓存过度拆片破坏 S3-FIFO。
- **[BlockCache.java](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/cache/block/BlockCache.java)** 新增动态软预算接口：
  - `public long setEffectiveMaxBytes(long targetBytes)`：将有效字节上限夹紧在 `[0, policy.maxBytes()]`（当 `policy.maxBytes() == 0` 时返回 `0` no-op），均分至各分片并在每分片 `lockAllWriteStripes()` 写锁内原子更新 `effectiveMaxBytes / smallMaxBytes / mainMaxBytes`（保持 `10% Small / 90% Main`），随后循环执行 `while (usedBytes > effectiveMaxBytes && evictOne(0, false)) {}` 立即驱逐最冷块释放堆外内存；
  - `public long effectiveMaxBytes()`：无锁读取当前生效软预算（`maxBytes()` 仍返回原始配置硬上限，100% 兼容既有接口与单测）；
  - 全过程严守 `smallBytes + mainBytes == usedBytes <= effectiveMaxBytes` 与 `P0-10` 零堆外 UAF 红线。

---

### 2.2 目标二：cgroup v2 / v1 Autopilot 内存自感知与运行期反压闭环

#### (a) 纯 Java 零 JNI 跨平台探测：`CgroupMemoryDetector`（`io.tieringkv.memory`）
- **探测算法（兼容 Docker/K8s 容器命名空间 + 宿主机 `systemd-run --scope` 嵌套层级）**：
  1. **OS 守卫**：非 Linux（除非测试显式传入自定义 `Path cgroupRoot`）直接返回 `CgroupMemorySnapshot.unavailable("non-linux")`（零文件 I/O、零异常）。
  2. **cgroup v2 优先**（判定 `<cgroupRoot>/cgroup.controllers` 存在）：
     - 解析 `/proc/self/cgroup` 中的 unified 行 `0::<relPath>`，定位叶子目录 `leaf = resolve(cgroupRoot, relPath)`（若不存在——如容器私有 cgroup namespace——回退至 `cgroupRoot`）；
     - **自底向上遍历至 `cgroupRoot`**：逐级读取 `memory.max` 与 `memory.high`（`"max"` 表示无限制），记录祖先链中**最严格的有限值** `effectiveMax` 与 `effectiveHigh`，并锁定施加最严限额的目录 `enforcingDir`；
     - 从 `enforcingDir` 读取 `memory.current`、`memory.stat`（`anon`、`file`、`inactive_file`）与 `memory.events`（`high`、`max`、`oom`、`oom_kill`）；
     - 计算 **`workingSetBytes = max(0, currentBytes - inactiveFileBytes)`**（与 Kubernetes `container_memory_working_set_bytes` 精确同口径）。
  3. **cgroup v1 兼容回退**（当不存在 `cgroup.controllers` 时）：
     - 解析 `/proc/self/cgroup` 中含 `memory` 控制器的行，定位 `<cgroupRoot>/memory/<relPath>` 或 `<cgroupRoot>/memory`；
     - 读取 `memory.limit_in_bytes` 与 `memory.stat` 中的 `hierarchical_memory_limit`（过滤 `>= 1L << 50` 无限哨兵值，取二者较小者作为 `limitBytes`），同时读取 `memory.usage_in_bytes`、`total_inactive_file` / `inactive_file`、`total_cache` / `cache` 与 `memory.oom_control`（`oom_kill`）。
  4. **零重分配定时采样**：复用实例级 `byte[4096]` 缓冲 + 纯手写 ASCII 数字/键值行解析器读取 `memory.current / memory.stat / memory.events`，1s 周期单次采样 `< 30 µs`、零 `String.split()` / `List<String>` 分配。
- **跨平台降级矩阵**：
  | 运行环境 | `CgroupVersion` | `--memory-autopilot=auto`（默认） | `--memory-autopilot=on` | `--memory-autopilot=off` |
  | :--- | :---: | :--- | :--- | :--- |
  | **Linux cgroup v2（Docker / K8s / `systemd-run` 有限额）** | `V2` | 自动激活启动配额 + 1s 运行期闭环 | 激活 | 全关闭（仅保留 Profile/YAML） |
  | **Linux cgroup v1（旧容器运行时有限额）** | `V1` | 自动激活启动配额 + 1s 运行期闭环 | 激活 | 全关闭 |
  | **Linux 无限额（`memory.max=max` / 物理机 / WSL2）** | `NONE` | 安全降级为 no-op（不猜宿主机内存，不干扰 Profile） | 打 `WARN` 日志并回退至 `Runtime.maxMemory()` 堆水位兜底（见权衡 2） | 全关闭 |
  | **Windows / macOS** | `NONE` | 安全降级为 no-op（零异常、零线程） | 打 `WARN` 日志并回退至 `Runtime.maxMemory()` 堆水位兜底 | 全关闭 |

#### (b) 启动期自动配额公式 & 7 级配置优先级（`MemoryBudgetPlanner`）
- **严格 7 级优先级**（`CLI 显式参数 > -D > ENV > YAML 显式项 > Autopilot > Profile 默认 > 内置默认值`）：
  - 新增 `TieringConfig.ExplicitOverrides` 与 `TieringConfig.loadWithMetadata(...)`（完整保留所有既有 `TieringConfig.load(...)` / `loadOptional(...)` 签名且保持 100% 纯函数确定性，**绝不在 `TieringConfig.load()` 内部隐式读取 `/sys/fs/cgroup`**，防止 CI 容器环境污染既有配置单测！）。
  - 新增开关解析 `MemoryAutopilotMode`（`AUTO | ON | OFF`，严格 Fail-Closed 校验）：
    - CLI：`--memory-autopilot=auto|on|off`（同步补齐 `--memory-limit-mb=<N>` 便捷参数）
    - JVM `-D`：`-Dtieringkv.memory.autopilot` / `-Dtieringkv.memory.limit`
    - ENV：`TIERING_MEMORY_AUTOPILOT` / `TIERING_MEMORY_LIMIT`
    - YAML：`memory.autopilot: auto`（`TieringConfig.Memory` 保留单参兼容构造 `Memory(long maxBytes)`）。
  - 仅对 `ExplicitOverrides` 标记为 **未显式设置** 的字段应用 Autopilot 推荐值；一旦用户在 CLI / `-D` / ENV / YAML 显式声明了 `memory.limit` 或 `cache.block-cache-max-bytes` 等项，启动配额严格尊重显式值（若显式 `memory.limit` 超过容器总限额，则打印清晰 `WARN` 并保留运行期 OOM 保护闭环）。
- **基于 Stage 3.5 云端 NMT/smaps 实测校准的连续配额推导公式**：
  - 设有效容器限额 `C = minPositive(memory.max, memory.high)`：
    - **JVM 固有非堆/系统税**（Metaspace/CodeCache/CDS/G1 GC 结构/线程栈/Netty 池/OS 共享库）：
      $$\text{fixedTax}(C) = \text{clamp}\big(128\text{ MiB} + 0.04 \cdot C,\ \min(128\text{ MiB}, 0.35 \cdot C),\ 256\text{ MiB}\big)$$
    - **防突发安全余量**（吸收 G1GC 年轻代峰值、Compaction 瞬态缓冲、异步 `fadvise` 前的页缓存毛刺）：
      $$\text{headroom}(C) = \max(64\text{ MiB},\ 0.15 \cdot C) \quad (\text{当 } C \le 384\text{ MiB 时取 } 0.15 \cdot C)$$
    - **可用引擎净预算**：$\text{usable} = \max(32\text{ MiB},\ C - \text{fixedTax}(C) - \text{headroom}(C))$
    - **热层 `MemTable` 上限（`memory.limit`）**（折算 SkipList/对象头 `~1.5×` 膨胀 + 受 `0.35 × Runtime.maxMemory()` 硬帽保护防手配小 `-Xmx` 时 OOM）：
      $$\text{memLimit} = \min\Big(\text{clamp}\big(\text{round4MiB}(0.18 \cdot \text{usable}),\ 16\text{ MiB},\ 4\text{ GiB}\big),\ \max(16\text{ MiB},\ \lfloor 0.35 \cdot \text{jvmMaxHeap}\rfloor)\Big)$$
    - **冷层 `BlockCache` 字节上限（`cache.block-cache-max-bytes`）**（叠加细粒度 16 档对齐后 90%+ 净装率）：
      $$\text{blockCacheMaxBytes} = \text{clamp}\big(\text{round4MiB}(0.09 \cdot \text{usable}),\ 16\text{ MiB},\ 512\text{ MiB}\big)$$
      （在 `C <= 512 MiB` 极限容器下额外钳位 `<= 24 MiB` 以保 `512 MiB` 充足余量）
    - **后台并发与冷 I/O 自适配（未显式配置时）**：
      - `C <= 640 MiB`：`cold-fadvise=always`、`wal.shards=2`、`wal.max-segment-bytes=8 MiB`、`worker.shards=4`、`migrationWorkers=1`、`coldPendingThreshold=1 MiB`；
      - `640 MiB < C <= 1.5 GiB`：`cold-fadvise=always`、`wal.shards=4`、`wal.max-segment-bytes=16 MiB`、`worker.shards=4`、`migrationWorkers=2`、`coldPendingThreshold=2 MiB`；
      - `1.5 GiB < C <= 2.5 GiB`：`cold-fadvise=always`、`wal.shards=8`、`wal.max-segment-bytes=32 MiB`、`worker.shards=8`、`migrationWorkers=2`、`coldPendingThreshold=4 MiB`；
      - `C > 2.5 GiB`：保持 `Profile` 预设。
- **典型规格自动配额结果一览**（配合启动脚本自动 `-Xmx`）：
  | 容器限额 `C` | 启动器自动 JVM（未显式设 `JAVA_OPTS`） | `fixedTax` + `headroom` | Autopilot `memory.limit` | Autopilot `block-cache-max-bytes` | 4K/2K 块可缓存净热数据（新 16 档池） | `cold-fadvise` & `wal.shards` |
  | :---: | :--- | :---: | :---: | :---: | :---: | :---: |
  | **`512 MiB`** | `G1GC -Xms32m -Xmx216m` | `148 + 77 MiB` | **`48 MiB`** | **`24 MiB`** | `~21.3 MiB`（`~5,460×4K` / `~10,920×2K`） | `always` / `2` |
  | **`1 GiB`** | `G1GC -Xms64m -Xmx432m` | `169 + 154 MiB` | **`124–128 MiB`** | **`64 MiB`** | **`~56.9 MiB`（覆盖 100% 战场 A 38M 热集）** | `always` / `4` |
  | **`2 GiB`** | `G1GC -Xms64m -Xmx942m`（compact）或 `ZGC -Xmx942m` | `210 + 307 MiB` | **`276–320 MiB`** | **`128 MiB`** | **`~113.8 MiB`（覆盖 100% 战场 B2 30M 热集）** | `always` / `8` |
  | **`4 GiB`** | 按 Profile（`standard` ZGC `-Xmx2048m`） | `256 + 614 MiB` | **`580–716 MiB`** | **`256 MiB`** | **`~227.6 MiB`** | `write_scan` / `16` |
- **启动脚本与容器镜像联动**（[deploy/Dockerfile:44](file:///e:/学习/Mini-redis项目/tiering-kv/deploy/Dockerfile#L44)、[scripts/tiering-kv.sh:26-42](file:///e:/学习/Mini-redis项目/tiering-kv/scripts/tiering-kv.sh#L26-L42)）：
  - 当外部未设置 `JAVA_OPTS` 且未显式关闭 `--memory-autopilot=off` / `TIERING_MEMORY_AUTOPILOT=off` 时，自动探测 Linux cgroup 有限限额 `C_MB`：
    - `C_MB <= 1536`：强制安全选用 G1GC 紧凑堆 `-Xms<clamp(C_MB/16, 32, 64)>m -Xmx<clamp(C_MB*42/100, 128, 640)>m`（彻底消除 `512 MiB` 容器中硬编码 `-Xmx512m` 导致的 OOM！）；
    - `1536 < C_MB <= 3072`：`compact` 用 G1GC `-Xms64m -Xmx<C_MB*46/100>m`，`standard` 用 ZGC `-Xmx<C_MB*46/100>m`；
    - 无 cgroup 限额或 `> 3072 MiB`：100% 保持现有 Stage 3/3.5 行为；
  - 严守非 root `USER 10001:10001`、`HEALTHCHECK`、JSON 数组 `exec ENTRYPOINT` 与外部 `CMD` 透传零冲突红线。

#### (c) 运行期轻量级闭环反压：`CgroupMemoryAutopilot`（1s 周期、带滞回防抖、零锁序反转）
- 单守护线程 `tiering-mem-autopilot`（注册进 [ShutdownManager](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/lifecycle/ShutdownManager.java) 优雅关闭），每 `1000 ms` 零重分配采样 `CgroupMemoryDetector.sample()`，以 `pressureRatio = workingSetBytes / limitBytes` 与 `totalRatio = currentBytes / limitBytes` 驱动 4 档滞回状态机：

| 状态 | 进入条件 | 退出回落条件（滞回防抖） | 触发动作（全部遵循 `L1..L5b` 无环锁序） |
| :--- | :--- | :--- | :--- |
| **`NORMAL`** | 初始态 | — | 解除外部写背压；若 `BlockCache` 处于收缩态，每 5s 平滑恢复 `+25%` 直至 `100%` 基准上限（防抖动） |
| **`ELEVATED`** | `pressure >= 0.75` 或 `total >= 0.88` | `pressure < 0.68 && total < 0.80` | ① 若 `fileBytes >= 32 MiB` 或 `total >= 0.88`，调 `coldStorage.adviseAllOpenTablesDontNeedAsync()` 异步清理页缓存；② 若 `memTable.used >= 50% max`，调 `flushScheduler.scheduleFlush()` 提前降冷；③ 若 `pressure >= 0.75`，将 `BlockCache` 软上限收缩至 **`75%`** + `memoryPool.trimIdle()` |
| **`HIGH`** | `pressure >= 0.85` | `pressure < 0.78` | ① 异步清理全部冷表页缓存；② 若 `memTable.used >= 25% max`，调 `flushScheduler.scheduleFlush()`；③ 将 `BlockCache` 软上限收缩至 **`50%`**（保底 `4 MiB`）+ `memoryPool.trimIdle()` |
| **`CRITICAL`** | `pressure >= 0.92` | `pressure < 0.85` | ① 每 tick 异步清理全部冷表页缓存；② 若 `memTable.size() > 0` 立即 `scheduleFlush()`；③ `BlockCache` 应急收缩至 **`25%`**（保底 `2 MiB`）+ `memoryPool.trimIdle()`；④ 设置 `BackPressureController.setExternalCritical(true)` 启动写入有界等待/反压（位于 `L3(keyLock)` 外侧，零死锁！回落 `< 0.85` 时立即解除并 `notifyStateChanged()` 唤醒等待线程） |

- **冷层异步整库清理钩子**：在 [ColdStorageEngine.java](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/cold/ColdStorageEngine.java) 新增 `adviseAllOpenTablesDontNeedAsync()`——无锁读取 `volatile TableSlot[] tableSlots`，遍历将每个 `.sst` 的 `(path, fileSize)` 投递至 Stage 3.5 已建成的去重异步执行器 [ColdFadviseExecutor.enqueueDontNeedFile](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/main/java/io/tieringkv/storage/io/ColdFadviseExecutor.java#L41-L46)，全程不持 `rwLock`、不阻塞前台读写、严守 `ENOENT` 静默红线。

#### (d) 可观测性增量（`/metrics` 与 `INFO memory`）
- **`INFO memory`**（[ServerInfoProvider.java:231-250](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/observability/ServerInfoProvider.java#L231-L250)）：在原有字段后追加 `cgroup_version`、`cgroup_memory_limit_bytes`、`cgroup_memory_high_bytes`、`cgroup_memory_current_bytes`、`cgroup_memory_working_set_bytes`、`cgroup_memory_file_bytes`、`memory_autopilot_mode`、`memory_autopilot_active`、`memory_autopilot_level`、`memory_autopilot_pressure_ratio`、`memory_autopilot_block_cache_effective_max_bytes`、`memory_autopilot_{flush_triggers,cache_shrinks,fadvise_triggers,backpressure_activations}`。
- **Prometheus `/metrics`**（[ManagementHttpServer.java:136-273](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-server/src/main/java/io/tieringkv/observability/ManagementHttpServer.java#L136-L273)）：暴露 `tieringkv_cgroup_memory_{limit,current,working_set,file}_bytes`、`tieringkv_cgroup_oom_events_total`、`tieringkv_memory_autopilot_{active,level,pressure_ratio}`、`tieringkv_block_cache_effective_max_bytes` 及 `tieringkv_memory_autopilot_actions_total{action="flush|shrink|fadvise|backpressure"}`。

---

## 3. Architectural Trade-Offs Requiring Decision（4 项关键权衡待拍板）

以下 4 项核心权衡已给出工程推荐默认（均排在选项 1），请您审阅批复：

### 权衡 1：`DirectBufferPool` 细粒度 `SIZE_CLASSES` 档位方案 & 对 `Wave10C` 单测的处理
- **选项 1（推荐）**：升级为 **16 档细粒度表** `{1024, 2048, 2304, 3072, 4096, 4608, 6144, 8192, 9216, 12288, 16384, 18432, 32768, 65536, 131072, 262144}` + 分级闲置桶上限（总闲置池 `21.75 MiB -> 4.06 MiB`），同时显式授权更新唯一一处既有契约测试 [Wave10CStoragePoolAndFenceTest.java:63,69](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/test/java/io/tieringkv/storage/cold/Wave10CStoragePoolAndFenceTest.java#L63-L69)（line 63 改为 `<= cachedBlocks * 4096L` 且非零以兼容小于 4K 的尾块，line 69 `4113 B -> 4608 B`）。
  - *优点*：一次性同时根治 `2 KiB`（`2,110 -> 2,304 B`）、`4 KiB`（`4,158 -> 4,608 B`）、`8 KiB`（`8,254 -> 9,216 B`）、`16 KiB`（`16,446 -> 18,432 B`）全谱系 `~49%–75%` 浪费，所有主流负载 `BlockCache` 有效容量立涨 **`+78%`～`+255%`**，且零磁盘格式改动、零 UAF 风险。
- **选项 2**：保持 5 档不动、改做 2 MiB Off-Heap Slab Arena。实现与 GC/UAF 回收复杂度高出数倍，且仍需重构 `BlockCache` 所有权模型，投入产出比远不如选项 1。

### 权衡 2：`--memory-autopilot=on` 在非 Linux / 无 cgroup 限额环境下的行为
- **选项 1（推荐）**：**优雅降级 + 明确 `WARN` 日志**——当用户显式传 `--memory-autopilot=on` 但未检测到有限 Linux cgroup 限额（如本地 macOS/Windows 开发机或未设限的物理机）时，不拒绝启动，而是打印一条明确 `WARN` 并将运行期监控平滑退化为 `Runtime.maxMemory()` 堆水位兜底（`cgroup_version:none`、`memory_autopilot_active:0`）。
  - *优点*：同一套 Docker/Helm 启动命令在开发机、CI 和生产 K8s 间无缝移植，不会因本地测试无 cgroup 报错崩溃。
- **选项 2**：`--memory-autopilot=on` 严格 Fail-Closed 拒绝启动（仅 `auto` 模式降级）。优点是防止生产漏配 cgroup 限额被静默忽略，缺点是本地开发/裸机复用启动参数时易踩启动失败。

### 权衡 3：1 GiB 容器下 Autopilot 自动分配给 `BlockCache` 的比例（性能 vs 内存保守度）
- **选项 1（推荐）**：采用 **平衡偏性能配额**——`1 GiB` 自动给 `memory.limit = 128 MiB`、`block-cache-max-bytes = 64 MiB`（`512 MiB` 给 `48 MiB / 24 MiB`、`2 GiB` 给 `276–320 MiB / 128 MiB`）。
  - *优点*：叠加 16 档细粒度 `DirectBufferPool` 后，`1 GiB` 的 `64 MiB BlockCache` 可装下 `~57 MiB` 净热数据（100% 罩住战场 A `38 MiB` 热集），峰值 RSS 仍控制在 `~440–540 MiB`（低于 `1 GiB` 限额一半、零 OOM），直接把 `1C1G` 战场 A 推向追平/反超 Apache Kvrocks！且一旦发生极端压力，运行期 Autopilot 会在 `75% / 85% / 92%` 自动将 `BlockCache` 软收缩至 `48 / 32 / 16 MiB`。
- **选项 2**：超保守静态配额（`1 GiB` 仅给 `32 MiB BlockCache`）。峰值 RSS 更低（`~360 MiB`），但 `1C1G` 下会白白闲置超过 `600 MiB` 物理内存，错失 100% 热集命中的吞吐红利。

### 权衡 4：`deploy/Dockerfile` 与 `scripts/tiering-kv.sh` 是否同步启用 cgroup 自动 `-Xmx` 计算
- **选项 1（推荐）**：**同步启用**（仅当 `JAVA_OPTS` 为空且未显式 `--memory-autopilot=off` 时读取 cgroup `memory.max` 计算 `-Xms/-Xmx` 与 GC 选择，如 `512 MiB -> G1GC -Xms32m -Xmx216m`、`1 GiB -> G1GC -Xms64m -Xmx432m`）。
  - *优点*：真正兑现 **`512 MiB` 容器零手动参数 0-OOM 开箱即用**；若不改启动脚本，旧 `compact` 硬编码的 `-Xmx512m` 在 `512 MiB` 容器中必定被 Linux OOM Killer 强杀。
- **选项 2**：不动脚本、仍靠用户手动传 `JAVA_OPTS="-Xmx200m"`。违背 Innovation A “Zero-Tuning” 核心产品定位。

---

## 4. Compatibility & Existing Test Impact Audit（向后兼容性与需授权既有测试清单）

| 检查面 | 影响评估 | 详情 |
| :--- | :--- | :--- |
| **SSTable / WAL / Manifest / Checkpoint 磁盘格式** | **100% 向后兼容** | 磁盘字节格式零变更，新旧 `.sst` 双向无缝读写 |
| **`TieringConfig` / CLI / YAML / `INFO` / `/metrics`** | **100% 向后兼容** | `TieringConfig.load()` 保持纯函数零隐式文件系统副作用；所有新增字段/指标纯增量追加；`Memory` 保留单参兼容构造 |
| **需显式授权调整的既有单测（全仓唯一 1 处）** | **`Wave10CStoragePoolAndFenceTest`（2 行断言）** | [Wave10CStoragePoolAndFenceTest.java:63](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/test/java/io/tieringkv/storage/cold/Wave10CStoragePoolAndFenceTest.java#L63)（`liveBytes <= cachedBlocks * 4096L`，因为 `< 4K` 尾块现在能命中更省内存的 `3072 B` 桶）与 [line 69](file:///e:/学习/Mini-redis项目/tiering-kv/tiering-storage/src/test/java/io/tieringkv/storage/cold/Wave10CStoragePoolAndFenceTest.java#L69)（`4113 B` 旧块由 `8192 B` 升级优化为 `4608 B`）。其余全仓 `10,937` 项既有单测及 `scripts/cloud-gate.sh` 阈值 **0 改动、0 弱化** |

---

## 5. Atomic Implementation Plan（分步原子施工计划）

批准 `GO` 后切出分支 `feat/v7.3.2-cgroup-autopilot-and-direct-pool-alignment`，按以下 **5 笔原子提交** 推进（每步配 `Red -> Green` 证伪单测）：

1. **Commit 1（`DirectBufferPool` + `CachePolicy` + `BlockCache` 动态软预算）**：
   - `perf(memory): add 16-class headroom-aligned DirectBufferPool, trimIdle, and dynamic BlockCache soft byte budget`
   - 落地 16 档 `DirectBufferPool.SIZE_CLASSES` + 分级 `MAX_PER_BUCKET` + `trimIdle()`；修正 `CachePolicy.ofBytes` 除数为 `2048L`；新增 `BlockCache.setEffectiveMaxBytes(long)` / `effectiveMaxBytes()`；按授权更新 `Wave10CStoragePoolAndFenceTest:63,69`；
   - 新增 `InnovationADirectPoolAlignmentFalsificationTest`：证伪 `2 KiB`（`2,110 B -> 2,304 B`）、`4 KiB`（`4,158 B -> 4,608 B`）、`8 KiB`、`16 KiB` 真实 SSTable 块在 `32 MiB BlockCache` 中有效块数 `+75%+`；证伪 `setEffectiveMaxBytes` 并发读写 + 动态收缩/恢复零 UAF、`smallBytes + mainBytes == usedBytes <= effectiveMaxBytes` 与 `trimIdle()` 精准归零。
2. **Commit 2（`CgroupMemoryDetector` + `MemoryBudgetPlanner`）**：
   - `feat(memory): add zero-JNI cgroup v2/v1 detector and deterministic MemoryBudgetPlanner`
   - 落地 `CgroupMemoryDetector`（v2 祖先链最小限额 + `working_set` + `memory.events`、v1 `hierarchical_memory_limit` 回退、跨平台安全降级、零重分配采样）与 `MemoryBudgetPlanner`（`512Mi / 1Gi / 2Gi / 4Gi` 配额推导 + `0.35 × jvmMaxHeap` 护栏）；
   - 新增 `InnovationACgroupDetectorAndPlannerTest`：通过 `@TempDir` 模拟完整 Linux cgroup v2 嵌套树、v2 容器根、`memory.max=max`、v1 `9223372036854771712` 哨兵、畸形/缺失文件容错及 `256Mi–64Gi` 预算公式边界全覆盖。
3. **Commit 3（`CgroupMemoryAutopilot` 运行期闭环 + `BackPressureController` / `ColdStorageEngine` 接线）**：
   - `feat(storage): add runtime CgroupMemoryAutopilot with hysteresis flush, BlockCache shrink, async fadvise, and critical backpressure`
   - 落地 `BackPressureController.setExternalCritical(boolean)`、`ColdStorageEngine.adviseAllOpenTablesDontNeedAsync()` 与 `CgroupMemoryAutopilot`（4 档滞回状态机 + 1s 周期 + 平滑恢复 + 优雅关闭）；
   - 新增 `InnovationACgroupAutopilotRuntimeFalsificationTest`：通过可控模拟探针证伪 `NORMAL -> ELEVATED -> HIGH -> CRITICAL -> NORMAL` 全链路滞回防抖、仅页缓存高时不误杀 `BlockCache`、高水位提前 Flush + 软收缩、危险水位激活写背压（`L3` 外零死锁）及回落后即时唤醒写线程。
4. **Commit 4（CLI/Config 7 级优先级 + `Main` 接线 + 可观测性 + Docker/Shell 自动 `-Xmx`）**：
   - `feat(server,deploy): wire --memory-autopilot 7-level precedence, INFO/Prometheus metrics, and container auto-Xmx`
   - 落地 `TieringConfig.ExplicitOverrides` & `loadWithMetadata`、`--memory-autopilot=auto|on|off`、`--memory-limit-mb`、`Main` 装配与 `ShutdownManager` 托管、`ServerInfoProvider`（`INFO memory`）与 `ManagementHttpServer`（`/metrics`）全量指标，以及 `deploy/Dockerfile` & `scripts/tiering-kv.sh` cgroup 自动 `-Xmx`；
   - 新增 `InnovationAConfigPrecedenceAndObservabilityTest`：严格证伪 7 级优先级（`CLI > -D > ENV > YAML 显式 > Autopilot > Profile > 内置`）、非法值 Fail-Closed、`/metrics` 与 `INFO memory` 字段完备性。
5. **Commit 5（全量门禁、云端三档容器实测、战场 A/B2 复赛、Post-Gate 排雷与文档收口）**：
   - 执行全量本地与云端验收并将实测原始数据回填至 `ADR-0407` 与 `PROJECT_STATE.md`，汇报后等待审阅合入 `develop`。

---

## 6. Verification Gates & Quantified Acceptance Targets（量化验收门禁）

### 6.1 本地 WSL2 强制门禁
- 4 核心模块全量非基准单测 100% 全绿；
- `SpotBugs High = 0`；
- 合并 JaCoCo **4/4 模块达标**（`LINE >= 80%, BRANCH >= 70%`）且 `bash scripts/coverage-check.sh` 与 `bash scripts/version-check.sh` 通过；
- `deploy/Dockerfile` 非 root `USER`、`HEALTHCHECK`、`exec ENTRYPOINT` 与参数透传无回归。

### 6.2 双云实测与横向复赛验收目标（ESSD / HDD，严守脱敏与零残留红线）

| 验收维度 | `v7.3.1` 基线 | `v7.3.2`（Innovation A）量化验收目标 | 对标参照 |
| :--- | :--- | :--- | :--- |
| **双云 `cloud-gate.sh --quick --stage=stage3`** | `9/9 PASS` | **`9/9 PASS`**（零阈值弱化，含 `essd_1c1g_short_limit` 与 `tmpfs ENOSPC`） | 硬门禁 100% |
| **零手动调参三档容器 0-OOM 实测（`512Mi` / `1Gi` / `2Gi`，`Swap=0`，仅传默认/无手调内存参数，写入 `3–5×` 冷数据 + 混合读写）** | `512Mi` 旧 `-Xmx512m` 必 OOM；`1Gi / 2Gi` 需手动配参数 | **`512Mi`、`1Gi`、`2Gi` 三档全部 `oom=0`、`err=0`**；`/metrics` 与 `INFO memory` 精确上报 cgroup 限额、真实 Working Set、自动配额与 Autopilot 水位动作 | Zero-Tuning 核心交付 |
| **战场 A（`1C1G / Swap=0`，380 MiB 4K 不可压缩 + 90/10）** | `6,061/s`（`p50=0.75 / p99=9.81ms`），`disk=456M` | **`>= 8,500–11,000/s`**，**`p99 <= 5.5ms`**，**`oom=0`**，**`Pss_File <= 30 MiB`**，磁盘保持 `~456M`（省 `48%`） | 追平/反超 Apache Kvrocks（`9,525/s`） |
| **战场 B2（`2C2G / Swap=0`，300 MiB 2K 不可压缩 + 12t 90/10 + 4t 冷扫）** | `biz=5,880/s`，`scan=2,100/s`，`p99=9.30ms`，`RSS=368M`，`disk=346M` | **`biz >= 8,500–11,000/s`**，**`p99 <= 5.5ms`**，**`Pss_File <= 30 MiB`**，磁盘保持 `~346M`（省 `50%`） | 追平/反超 Apache Kvrocks（`9,765/s`） |
| **Post-Gate 云端自由排雷（2~3 发）** | — | ① `512Mi` 容器极限冷数据突发写 + 强制触发 Autopilot `ELEVATED -> HIGH -> CRITICAL` 收缩与恢复验证（0 OOM、0 死锁、数据 100% 完整）；② 高并发 32 线程冷读中运行期动态反复收缩/恢复 `BlockCache` 软预算验证（0 UAF、0 堆外泄漏、0 报错）；③ 2K/4K/8K/16K 混合块长冷盘重启 + 并发冷扫验证 | 双云 `/tmp/tiering-exp-*` 清理零残留 |
