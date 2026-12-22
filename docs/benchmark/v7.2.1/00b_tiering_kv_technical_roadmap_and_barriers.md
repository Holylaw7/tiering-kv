# Tiering-KV 长期技术路线与四大壁垒突破规划

- **文档编号**：`00b-tiering-kv-technical-roadmap-and-barriers.md`
- **编制日期**：2026-12-17
- **当前基线**：`v7.2.1`（`main @ 71dedfa6`，`develop @ bdce9f74`）
- **定位说明**：衔接 `01-v7.2.1-cloud-baseline-and-roadmap.md`，将实测与跨模型审计暴露的**四大决定性技术壁垒**正式纳入中长期研发排期（Stage 1 → Stage 7），供后续每阶段立项、起草 ADR 与 Neon 执行时作为最高纲领。
- **安全声明**：本文档不含任何服务器 IP、SSH 别名或私钥，可直接归档入库。

## 1. 当前实测边界与为什么要划分“四大壁垒”

截至 2026-12-17，双机云端长稳实验已验证 `v7.2.1` 具备扎实的单机运行底盘（2C4G 云 HDD 24h 12.8 亿次零错、慢盘连续 40 次 `kill -9` 强杀恢复 `err=0/0 corr=0`、4C8G ESSD 500k keys 21h 完成 1,133 次 Compaction 零泄漏），但同时也清晰暴露出**仅靠修 Bug 无法跨越的四道架构级天花板**：

1. **冷层全量 `mmap` + 粗粒度全量合并 + 静态限速**：500k keys 下冷层涨到 `1.6 GiB` 时，`rss` 冲至 `3,635 MiB`，静态 `20 MB/s` 限速导致 Compaction 线程 `51.2%` 时间处于休眠，`sst` 堆至 `13` 张时前台吞吐骤降 91%（`44K → 3.9K ops/s`，曾现 `300 ms` Write Stall）。
2. **JVM 堆内对象膨胀**：热限 `256 MiB` 但扣除冷层映射后的固定进程底座仍高达 `1.69–1.93 GiB`，限制了 `512Mi–1Gi` 小容器的承载密度。
3. **分布式动态拓扑尚未接线**：`RegionManager`、`SplitController`、`MergeController`、`SlotMigrationManager`、`RegionTransferManager` 目前仍为 `src/main` 未接线原型，集群仅支持静态分片。
4. **分布式缺乏真实网络混沌与线性一致性检验**：Multi-Raft 与 2PC 尚未在真实跨节点延迟、丢包、网络分区与时钟漂移下跑通历史线性一致性验证。

## 2. 四大决定性技术壁垒拆解

| 编号 | 技术壁垒 | 现状卡点 | 核心突破方案 | 排期归属 |
| :--- | :--- | :--- | :--- | :--- |
| **壁垒 1** | **冷层写放大与内存解耦** | 全量 `mmap` 致 RSS 1:1 爬升；静态限速引发 Write Stall；单层全量合并在高容量下写放大高 | **近端**：`pread + 定额 BlockCache`（`--cold-io-mode=pread\|mmap`）+ 提前 L0 合并（`sst >= 4`）+ AIMD 迟滞自适应限速<br>**远端**：局部 Leveled Compaction + 大 Value KV 分离（Blob/WiscKey）+ 可选 S3/OSS 三级冷归档 | Stage 3（近端）<br>Stage 6（远端） |
| **壁垒 2** | **JVM 内存密度与对象头放大** | 百万级热 Key/Value 为独立堆对象，对象头 + 指针 + GC 呼吸空间吃掉 `1.7–1.9 GiB` 底座 | Slab / Arena 紧凑字节块（或 Java 25 FFM `MemorySegment` 堆外内存）重构 `MemTable` + Compact Profile 封顶 Netty Arena/EventLoop + 小堆 GC 归还调优 | Stage 3 |
| **壁垒 3** | **分布式动态拓扑（Split/Merge/迁移）** | 仅支持静态分片，热点 Region 无法在线分裂、扩缩容无法无停机均衡 | 正式接线并重构 `RegionManager` / `SplitController` / `MergeController` / Raft ConfChange / `StreamingMigrator`，补齐原子 Epoch 校验与路由刷新 | Stage 7 |
| **壁垒 4** | **分布式混沌与线性一致性验证** | 仅停留在单机单测与本地回环，缺乏分区/脑裂/丢包下的客观正确性证据 | 3 节点 Docker + `tc netem` / `iptables` 网络分区与慢盘故障注入 + 自动化线性一致性历史校验器（迷你 Jepsen） | Stage 4–5 |

## 3. 完整七阶段研发排期总表（Stage 1 → Stage 7）

遵循 **「先单机止血 → 再压单机内存出师 → 再焊死静态集群 → 再提分布式性能与混沌验真 → 最后攻克深层 LSM 与动态拓扑」** 的递进原则，严禁跨阶段同时铺开多条战线。

| 阶段 | 代号 / 目标里程碑 | 攻克目标与核心交付 | 准出验收红线（Go/No-Go） |
| :--- | :--- | :--- | :--- |
| **Stage 1** | **Batch 1（`v7.2.2` / `ADR-0403`）**<br>单机持久化与不变量加固 | 清零 4 P0 + 8 P1（WAL 墓碑落冷、BGSAVE 顺序、TTL 冷键复活、`TK` 命名空间防崩、Checkpoint 前 `flushAndForce`、`copyUp` 锁收敛、`ShutdownManager` 异常捕获） | 全部缺陷先 `Red → Green` 证伪单测；CI 绿灯；2C4G 慢盘 24h `kill -9` 复测 `0` 错 |
| **Stage 2** | **Batch 2（`v7.2.3`）**<br>服务端抗 OOM 背压与安全边界 | 清零 2 P0 + 8 P1（RESP 帧与查询缓冲上限、Netty `isWritable()` 字节写背压、内联 GET 限流、复杂类型解码校验、`BLPOP` 断连取消、ACL 前缀与规则顺序修复、`SCAN`/`PUBLISH` 边界） | 慢客户端与恶意大包攻击脚本压测不 OOM；CI 绿灯 |
| **Stage 3** | **Low-Footprint & 自适应限速（`v7.3.0`）**<br>突破壁垒 1（近端）+ 壁垒 2<br>**【单机正式对外发布线】** | 1. NMT 六项内存剖析定基线；<br>2. `SSTableReader` 支持 `pread + 定额 BlockCache` 切断 1:1 RSS 爬升；<br>3. `sst >= 4` 提前合并 + `AdaptiveCompactionRateLimiter`（双信号 + `low=3/high=6/critical=10` 迟滞带 + AIMD + 前台 `fsync` 刹车 + 锁外 `parkNanos` 零 Pinning）；<br>4. `--profile=compact`（封顶 Netty 线程与 Arena、G1 vs ZGC 小堆对比）+ Slab `MemTable`；<br>5. 清理 README 历史口径，补齐同机 **Valkey vs Kvrocks vs Tiering-KV** 公开 Benchmark | 1. `1C1G` Docker（`--cpus=1 --memory=1g --memory-swap=1g`）稳扛 `>= 1.5–2.0 GiB` 冷数据 2h：`0` OOM、稳态 `rss < 750 MiB`、合并尖刺 `< +100 MiB`、`P99 < 5 ms`；<br>2. 4C8G 500k keys 消除 `300 ms` Write Stall；<br>3. 通过 DeepSeek 第一轮增量只读复审（`0` P0/P1） |
| **Stage 4** | **Batch 3（`v7.4.0`）**<br>静态 Multi-Raft / 2PC / RPC 加固 | 清零 11 P0 + 14 P1（Raft 选举/提交/快照/持久化原子替换/Follower 内存防泄漏；2PC 事务 ID epoch、参与者恢复、`decisionDurable` 防脑裂、16 位编解码截断、RPC 鉴权 fail-closed 与写背压） | 全部缺陷 `Red → Green`；3 节点 Docker 静态集群基础故障切换与 2PC 恢复测试全绿 |
| **Stage 5** | **分布式性能与混沌验真（`v7.5.0`）**<br>突破壁垒 4 + 协议级提速 | 1. **混沌与线性一致性验证**：3 节点 Docker + `tc netem` / `iptables` 网络分区、丢包、慢盘注入 + 线性一致性校验器；<br>2. **协议提速**：单分片 **1PC** + 跨分片 **Async Commit**、**LeaseRead / Batch ReadIndex**、**Raft Pipeline + 异步 Apply**、跨 Region 合并 **Group Commit + Batch RPC** | 1. 连续多轮分区/强杀混沌测试 `0` 线性一致性违例；<br>2. 3 节点真实 RTT（2ms / 20ms）下，2PC 延迟较 Stage 4 降 `>= 40%`、分布式读吞吐提 `>= 2×`；<br>3. 通过 DeepSeek 第二轮集群只读复审 |
| **Stage 6** | **深层 LSM 引擎升级（`v8.0`）**<br>突破壁垒 1（远端） | 1. **局部 Leveled Compaction**（按 Key Range 分层合并，压低 `10–50 GiB` 场景写放大）；<br>2. **大 Value KV 分离**（Blob/WiscKey 思路，避免大 Value 参与 LSM 反复重写）；<br>3. **三级冷归档**（可选将最冷 SSTable 沉降至 S3 / MinIO / OSS） | 单机 `20–50 GiB` 冷数据下空间放大 `< 1.3×`、写放大显著下降，持续高压写入无 Write Stall |
| **Stage 7** | **动态分布式拓扑（`v9.0`）**<br>突破壁垒 3（终极壁垒） | 正式接线并生产化 `RegionManager`、`SplitController`、`MergeController`、Raft ConfChange 成员变更与无停机 `RegionTransfer` / 均衡调度 | 3→5 节点在线扩容 + 热点 Region 在线 Split 期间持续写入零报错、混沌线性一致性全绿 |

## 4. 阶段推进与防失控纪律

1. **严禁跳过 Stage 3 直接堆分布式特性**：单机冷热低内存是 Tiering-KV 的核心立足点；Stage 3 达成 `1C1G` 容器硬限认证并完成三方同台 Benchmark 后，单机版即具备对外发布与接受社区检验的条件（届时 Multi-Raft / 2PC 在文档中明确标注 `Experimental`）。
2. **严禁为功能数量扩面**：在 Stage 1–5 期间，**永久冻结** SQL、向量检索（HNSW）、时序、复杂多模等外围新功能扩张，只修安全/一致性 Bug，不加新特性。
3. **坚持“先实测定基线、再立 ADR、先证伪后修复、最后跨模型增量复审”**：每一阶段开始前必须有前一阶段的真实云端实测档案（`01`、`02`、`03`…）作为量化输入，绝不拍脑袋优化。
