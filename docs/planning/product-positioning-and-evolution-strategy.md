# Tiering-KV 产品定位与错位演进战略

* **文档日期**：2026-12-21
* **项目基线**：`feat/v7.3.2-cgroup-autopilot-and-direct-pool-alignment`（基于 `develop @ 1f0d25ba`；Prompt 1、Stage 1 `ADR-0403`、Stage 2 `ADR-0404`、Stage 3 `v7.3.0 / ADR-0405`、Stage 3.5 `v7.3.1 / ADR-0406` 均已合入 `develop` 且远端 CI **26/26 全绿**；Innovation A `v7.3.2 / ADR-0407` 已完成全量实现、WSL2 4 模块门禁、双云 `cloud-gate` 9/9、`512Mi/1Gi/2Gi` 零调参 0-OOM、战场 A/B2 复赛与 3 发排雷，待审阅合入 `develop`）
* **文档定位**：锚定 `tiering-kv` 后续开发的主攻层面、明确与 Apache Kvrocks 等成熟 C++ 竞品的错位边界，确立“**先打穿内核性能与内存账，再向外演进生态**”的执行铁律，并直接服务于公开发布 README（Prompt 4）与中长期演进决策。

## 1. 核心战略判断：避开老战场，打穿错位长板

**核心结论**：`tiering-kv` 绝不应以“100% 复刻 Apache Kvrocks 的大而全 Redis 替代品”为目标，而应坚定走 **纯 Java 25 零 JNI、极限小内存零调优冷热分层引擎** 的错位路线；在先把内核性能与内存开销压榨到位（Stage 3 + Stage 3.5）后，再向 **cgroup 零调优自驱**、**AI Agent 轻量级统一记忆层** 与 **Multi-Raft + S3 三级分层强一致存储** 演进。

### 为什么不跟 Kvrocks 拼“大而全 Redis 兼容”

* **生态差距客观存在**：Apache Kvrocks 是 Apache 顶级项目，底层站在 Facebook 十几年打磨的 C++ RocksDB 之上，经过线上百 TB 级流量验证，支持约 300+ 条 Redis 命令、完整 Lua 5.1 脚本引擎（`EVAL`/`EVALSHA`/`FUNCTION`）、SubKey 粒度的百万元素 Big Key、以及原生 `PSYNC`/Sentinel/Cluster 与 Namespace 多租户。
* **盲目补齐投入产出比极低**：去补齐几百条冷门命令、嵌入完整 Lua 5.1 沙箱或重写全部复合数据结构为 RocksDB SubKey 模型，工程量极其庞大；即便全部做完，大型存量业务仍会优先选择成熟的 C++ Kvrocks 或 Valkey。
* **错位优势已经实测跑通**：纯 Java 25 单 JAR（`7.6 MiB`、零 JNI）在热路径吞吐、部署极简度、内存安全与现代内核能力（FFM `posix_fadvise` / `io_uring`）上拥有天然优势。在 `v7.2.1` 云端实测中，2C2G 不可压缩 300 MiB 90/10 热点 + 4 线程冷扫污染负载下，`tiering-kv` 在全部 5 项性能指标上反超 Kvrocks（`4,006.7` vs `3,817.4 ops/s`、`P99 10.02` vs `11.17 ms`），且磁盘占用减少 `35%`（`423` vs `651 MiB`）；`P=16 SET` 吞吐领先 Kvrocks `2.37×`。

## 2. 客观竞品对照：Tiering-KV vs Apache Kvrocks

| 对比维度 | Apache Kvrocks（C++ / RocksDB） | Tiering-KV（纯 Java 25 / 自研零 JNI 引擎） | 战略启示 |
| :--- | :--- | :--- | :--- |
| **Redis 命令与 Lua** | 约 300+ 条命令，原生完整 Lua 5.1 脚本引擎 | `138` 条核心命令，无 Lua 运行时（`EVAL`/`SCRIPT LOAD` Fail-Fast `NOT_AVAILABLE`） | 坦诚标注不支持 Lua，不强行追赶 300+ 命令 |
| **大集合（Big Key）模型** | Metadata + 独立 SubKey，百万元素单点读写 $O(1)$ | 整键编解码，设 `65,536` 元素 / `16 MiB` 单集合防 OOM 上限 | 明确面向常规 KV 与中小集合场景，不承诺百万级 Big Key |
| **热冷分层与热路径性能** | 无独立纯内存热层，每次读写经过 RocksDB LSM 栈 | 独立内存热层 `MemTable` + 异步冷分层，Pipeline 与热点混合负载占优；`P=1` 单请求仍有压榨空间 | 先把 `P=1` 与冷读 miss 压到极致，再放大热冷混合长板 |
| **小规格容器与调优成本** | 需人工调优 RocksDB 数十项参数（BlockCache/WriteBuffer/Level） | `7.6 MiB` 单 JAR 零 JNI；`--profile=compact` + 未来 cgroup Autopilot 零调优 | **核心破局点**：把“零调优塞进 1C1G/512Mi 容器”做到极致 |
| **高可用与一致性模型** | 成熟 `PSYNC` 异步主从、Sentinel、Cluster + `kvrocks-controller` | 规划 Stage 4–5 Multi-Raft 强一致 + Jepsen 线性一致性验证 | 用强一致与三级分层拉开架构代差 |
| **开箱配套能力** | 偏传统 KV 服务端，管控与周边需额外拼装 | 原生内置 Vue Web 管控台、K8s Operator、S3 PITR、向量索引 | 底座性能到位后，切入轻量级 AI Agent 统一状态/记忆层 |

## 3. 演进前置门槛与三大演进层面

### 演进前置门槛：Stage 3.5（`v7.3.1 / ADR-0406` — 基于实测 JFR/NMT 校准后的内核深水区压榨）

**硬性原则**：底座内核性能与内存开销未压榨到位前，不急于向 AI Agent 适配层或分布式外扩。`v7.3.0` 横向复赛与 JDK 25 JFR / NMT / `GC.class_histogram` 实测已将原定 4 项假设精准校准为 **P0 → P1 → P2 → P3** 真实瓶颈排序（详见 [ADR-0406](../adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md)）：

1. **P0（最高 ROI）：冷读 `BlockCache` 抗扫描自锁根治 + `pread/fadvise` 热路径去抖**（原 #4 升格为 P0）：
   * 实测揪出 `ColdStorageEngine` 在命中率 `< 15%` 后按静态 `hashCode & 7 == 0` 永久封杀 `87.5%` 冷块进入 `BlockCache` 的数学死锁（`12.5% < 15%` 永不自愈），以及 `BlockCache` 在字节限容下未对 S3-FIFO `Small` 队列实施 `10%` 字节隔离的盲区；同步将 `pread` 升级为平台线程独占 `DirectByteBuffer` 零二次拷贝、`fadvise(ALWAYS)` 迁至异步去重后台线程（保持 `Pss_File <= 30 MiB`）。
2. **P1（极高 ROI）：`WALShard` `EVERY_SEC` 无阻塞异步刷盘 + `ChecksumValidator` 零分配**（精准打穿原 #2 与 #3 的尾延迟元凶）：
   * JFR 证实 `P=1` 中位延迟（`0.33ms` GET / `0.52ms` SET）已优于 Kvrocks，真正拖垮 `P=1 SET P99`（`28.0 ms`）、`P=16 SET P99`（`67.0 ms`）与 5 轮覆写尾延迟（`WAF` 已由 `4.22×` 降至 `3.39×`，但 `batch16_p99 = 37.55 ms` / `max = 1.13s`）的是 `WALShard` `EVERY_SEC` 持 `ioLock` 前台同步执行 `37–40 ms` `fdatasync`。通过有界异步 `detach` + 可唤醒后台双节奏刷盘（严守 `fsync=ALWAYS` 零退化、`ShutdownManager` 全量落盘与 `ENOSPC` Fail-Closed 错误锁存），彻底消除前台写停顿。
3. **P2（高 ROI）：`P=1` 热路径 CPU 与跨线程调度压榨**（聚焦原 #2，对 `MemTable` 旁路索引设数据决策门）：
   * 落地纯 JDK 25 无锁 MPSC `ShardQueue`（零新依赖、禁 Netty 内部类）、`HotKeyDetector/AccessCounter` 阈值自适应采样（`hotThreshold >= 512` 走 `1/8` 采样，削减 `12.1% -> ~1.5%` CPU）、Netty EventLoop 按 cgroup 核数精确对齐及生产禁用 `ResourceLeakDetector`。先复测是否已追平/反超 Kvrocks，再按 JFR 数据决定是否引入 `MemTable` 旁路 Hash 索引。
4. **P3（中高 ROI，替代原高风险 Slab `MemTable`）：冷盘索引元数据扁平化 + `--profile=compact` `-Xms64m`**（原 #1 实测重校准）：
   * `1C1G` 实测稳态 `VmRSS = 279 MiB` 已反超 C++ Kvrocks（`383 MiB`）`-104 MiB`，NMT + `GC.class_histogram` 证实全活堆仅 `27.3 MiB`、`MemTable` 对象仅占 `0.19 MiB`，真正随冷盘线性膨胀的是 `BlockIndex$IndexEntry` + `CacheKey[]`（`~40 MiB / GiB` 冷盘）。**暂缓高风险 Slab `MemTable`**，改为将 `BlockIndex` 扁平化为 4 个原始数组、消除 `SSTableReader.blockCacheKeys[]` 并将 `compact` 调整为 `-Xms64m`，每 `1 GiB` 冷盘索引堆降 `80%` 且 `1C1G` 稳态 `VmRSS` 下探至 `~210–240 MiB`。

### 第一优先级（产品护城河）：零调优、容器自驱的极限小内存分层引擎

这是 `tiering-kv` 最能打动中小团队、独立开发者与低成本云原生用户的核心价值：**用极低硬件成本（`1C1G`/`1C2G`/`2C4G` 云主机或 `512Mi–1Gi` K8s Pod），零调优稳定承载 5–10× 物理内存的冷热混合数据。**

1. **Stage 3（`v7.3.0` / `ADR-0405`，正在执行）**：
   * 落地冷盘 `pread` + Java 25 FFM `posix_fadvise(POSIX_FADV_DONTNEED)`（零 JNI、跨平台安全降级）+ 启动零数据块懒加载 + 有界字节 `BlockCache`。
   * 落地早期 L0 Compaction（`sst >= 4`）+ 墓碑占比回收（根治 90% 删除后冷盘滞留）+ `AdaptiveCompactionRateLimiter`（AIMD + `walFsyncP99` 前台刹车 + 无锁 GCRA）。
   * 落地 `--profile=compact`（默认 `MALLOC_ARENA_MAX=2` + 紧凑 G1GC）并在云端打通 `1C1G` 硬门禁（`cloud-gate.sh --quick --stage=stage3` 9/9 全绿）及 `Kvrocks` / `Valkey 8` 横向复赛。
2. **Innovation A（Route 3 + Route 2，位于 Stage 3.5 达标之后）**：
   * **cgroup v2 Autopilot（零调优自感知）**：进程启动与运行期自动读取容器/systemd cgroup 内存配额，动态划分 `MemTable` 热层、`BlockCache` 与 Compaction 预算，彻底消灭人工调参和突发 OOM。
   * **S3-FIFO 抗扫描缓存强化**：在冷热混合 + 全盘扫描/备份并发下进一步稳住热点击中率与 P99 尾延迟。

### 第二优先级（增量场景破圈）：AI Agent 轻量级统一状态与记忆存储层

这是当下最具增长潜力、且 Kvrocks 未重点卡位的增量场景。大量自建 AI Agent、MCP Server 与个人工作流部署在 `1C2G` 便宜 VPS 或本地容器上，最痛的痛点是为了同时满足“短期会话缓存 + TTL 过期 + 崩溃持久化 + 向量语义检索”，被迫维护 Redis + Qdrant/Milvus + Postgres 三套重服务。

* **天然底座优势**：`tiering-kv` 已在单 JAR 内原生具备 **RESP KV + TTL + WAL/PITR 零丢数持久化 + 冷盘低成本归档 + 内置向量索引**。
* **Innovation B（Route 4 落地方向）**：
  * 在内核性能与内存开销压榨到位后，薄封装一层 **AI Agent Memory Adapter**（会话状态管理、带 TTL 的短期工作记忆、向量召回的长期情景记忆、冷盘自动归档）。
  * 提供面向主流 Agent 框架与 MCP 生态的轻量接入示例，实现“一条 `java -jar` 跑通 Agent 全套记忆与状态存储”。

### 第三优先级（架构天花板与长期含金量）：三级分层（RAM → SSD → S3）+ Multi-Raft 强一致

面向长期系统工程沉淀与高阶开源影响力，沿着路线图 Stage 4–7 打造 Kvrocks 体系之外的架构代差：

1. **Multi-Raft 强一致与线性一致性验证（Stage 4–5）**：打通多副本强一致复制、分布式混沌注入与 Jepsen 级线性一致性校验，区别于传统 Redis/Kvrocks 的异步主从丢数风险。
2. **深度 Leveled Compaction + Blob/KV 分离 + S3 第三层冷归档（Stage 6）**：构建 **RAM（热）→ 本地 SSD（温）→ S3 对象存储（冷）** 的云原生三级分层架构，进一步压低海量历史数据的存储成本，并解决大 Value 写放大问题。
3. **动态拓扑与弹性扩缩容（Stage 7）**：结合已有 K8s Operator，补齐在线扩缩容与分片平滑迁移闭环。

## 4. 明确的 Non-Goals 与对外沟通边界（供 Prompt 4 README 直接复用）

在公开发布文档与技术传播中坚持**坦诚标注适用边界 + 可复现云端实测数据**，不做夸大宣传：

* **明确适合的场景**：
  * 预算受限的云主机（`1C1G` / `1C2G` / `2C4G`）与小规格 K8s Pod（`512Mi–1Gi`），需要承载 5–10× RAM 的冷热混合数据；
  * 追求单 JAR 零 JNI 部署、零复杂调优、开箱即带 Web 管控台与 S3 PITR 的中小团队与独立项目；
  * 需要单机统一承载 KV、TTL、持久化与向量检索的轻量级 AI Agent / 边缘服务。
* **明确不适合的场景（坦诚劝退）**：
  * 强依赖 Lua 脚本（`EVAL`/`EVALSHA`、Redisson 复杂锁脚本、BullMQ）的存量 Redis 业务；
  * 单 Key 包含数十万至数百万元素的超大 Hash/List/Set/ZSet（Big Key 场景应直接选用 Apache Kvrocks）；
  * 现阶段需要开箱即用大规模生产级分布式集群的业务（Multi-Raft 集群验收规划在 Stage 4–5）。

## 5. 演进节奏与验证里程碑

| 阶段 | 版本 / 代号 | 核心交付与战略意义 | 关键验收门禁 |
| :--- | :--- | :--- | :--- |
| **已完成** | **Stage 3 (`v7.3.0` / `ADR-0405`)** | `pread` + FFM `posix_fadvise` + 懒加载 + 有界 `BlockCache` + 墓碑回收 + `AdaptiveCompactionRateLimiter` + `--profile=compact` | 已合入 `develop @ 318ecd95`，远端 CI **26/26 全绿**，`cloud-gate` **9/9 全绿**，`1C1G` 稳态 RSS `279 MiB`（`< 550 MiB`，暂缓 Slab `MemTable`） |
| **已完成** | **Stage 3 横向复赛 + JFR 摸底** | 云端 `1C1G` & `2C2G` 同场对比 `Tiering-KV v7.3.0` vs `Kvrocks` vs `Valkey 8` + JFR/NMT/Histogram/WAF 诊断 | 完整双云横向基线落地：内存/磁盘/P16 全面反超 Kvrocks，精准揪出 `BlockCache` 12.5% 自锁死锁与 `WALShard` `37ms` 同步刷盘元凶 |
| **已完成** | **Stage 3.5 (`v7.3.1` / `ADR-0406`)** | P0 `BlockCache` 死锁根治 + `ColdReadDoorkeeper` + S3-FIFO 字节隔离 + 异步 `fadvise`、P1 `WALShard` 无阻塞 `EVERY_SEC`、P2 纯 JDK MPSC `ShardQueue` / 采样 / Netty 对齐、P3 扁平 `BlockIndex` + 原始键 `BlockCache` + `-Xms64m` | 已合入 `develop @ 1f0d25ba`，远端 CI **26/26 全绿**；`cloud-gate` **9/9 全绿**；稳态 `P=1 SET 63.6K (P99=5.0ms)`、`P=1 GET 79.7K (P99=0.76ms)`、`P=16 GET 1.04M` 全面反超 Kvrocks（关闭 `MemTable` 旁路索引决策门）；Post-Gate 3 发排雷 **3/3 PASS** |
| **已完成（待合入）** | **Innovation A (`v7.3.2` / `ADR-0407`)** | 零 JNI cgroup v2/v1 Autopilot（`--memory-autopilot` 7 级优先级 + 运行期 4 档滞回反压 + POSIX 自动 `-Xmx`）+ `DirectBufferPool` 12 档 headroom 对齐 & `2 KiB` 成对装箱 | `cloud-gate` **9/9 全绿**（`essd_1c1g_short_limit` `3,702/s, P99=4.14ms`）；`512Mi / 1Gi / 2Gi`（`Swap=0`）零调参全部 **0-OOM / 0 错误**（碎片率 **`9.6%–10.0%`**）；战场 A 飙升至 **`9,174.9/s (+51.4%), P99=3.89ms, steady_rss=335.2M`（低 Kvrocks `-47.8M`）**；战场 B2 飙升至 **`biz=8,114.1/s (+38.0%), P99=6.17ms, disk=256.9M`（省盘 `>60%`）**；Post-Gate 3 发排雷（含 `360Mi` 活体动态收缩）**3/3 PASS** |
| **中期 B** | **Innovation B（Route 4）** | AI Agent 轻量级统一记忆/状态层适配（KV + TTL + 向量 + 冷盘归档） | 端到端 Agent / MCP 单 JAR 部署样例与性能基线 |
| **长期** | **Stage 4–7 (`v7.4.0`–`v9.0`)** | Multi-Raft 强一致、分布式混沌与线性一致性、Leveled + Blob/KV + S3 三级分层、动态拓扑 | Jepsen 线性一致性门禁、S3 三级冷归档压测与 Operator 弹性扩缩容 |
