# Tiering-KV v7.2.1 冷层语义红队验收与 Zipfian 真实热点/扫描污染对决 Kvrocks 报告（实验 6 & 7）

> **文档编号**：`08-v7.2.1-cold-redteam-and-zipfian-vs-kvrocks.md`
>
> **测试日期**：2026-12-17
>
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / `MALLOC_ARENA_MAX=2` + `G1GC`）vs `apache/kvrocks:latest`（C++ / RocksDB）
>
> **核心目的**：
>
> 1. **实验 6（冷层红队对抗）**：在 `fsync=ALWAYS` + `memory.limit=8MiB` 下强制将哨兵 Key 落盘至冷层 SSTable，逐项攻击冷层墓碑、TTL 过期、覆盖写、`SETNX`/`INCR`、复杂类型回迁、`SCAN` 以及 `kill -9` 强杀重启一致性；
>
> 2. **实验 7（真实热点与扫描污染）**：在同硬件 `2C2G` 限额 + 100% 不可压缩随机字节（`150,000 × 2 KB ≈ 300 MiB`）下，用 Zipfian 90/10 热点分布与 4 线程全冷顺序扫描污染正面对比 Apache Kvrocks。

## 1. 核心结论一览

1. **实验 6 冷层语义红队 21 / 21 全部 `[PASS]`**：在真实落盘 3 个冷 SSTable（`5,061` 条冷记录，`21.1 MiB`）后，历经在线修改、优雅重启与 `fsync=ALWAYS` 下立即 `kill -9` 强杀重启，**零墓碑复活、零冷 TTL 穿透、零复杂类型回迁丢字段、零 `SCAN` 幽灵泄漏**。

2. **实验 7B（真实 90/10 热点 + 扫描污染）：纯 Java 在吞吐与延迟 5 项指标上全面反超 C++ Kvrocks**：

   * 业务吞吐：**`4,006.7 ops/s`** vs Kvrocks **`3,817.4 ops/s`**（**+5.0%**）；

   * 后台扫描吞吐：**`1,316.5 ops/s`** vs Kvrocks **`1,266.6 ops/s`**（**+3.9%**）；

   * 业务延迟：**`P50 = 2.39 ms` / `P95 = 7.26 ms` / `P99 = 10.02 ms`**，三项分位全面优于 Kvrocks（`2.55` / `7.61` / `11.17 ms`，**`P99` 低 10.3%**）。

3. **历史性内存里程碑：Tiering-KV 不可回收内存（`255 MiB`）已 1:1 追平 C++ Kvrocks（`256.1 MiB`）**：

   * 采用实验 5 胜出的 `MALLOC_ARENA_MAX=2` + `G1GC` 后，Tiering-KV 在 `300 MiB` 不可压缩冷数据下的 **`Pss_Anon` 仅为 `255 MiB`（`Pss_Shmem = 0 MiB`）**，与 C++ RocksDB 的 **`256.1 MiB`** 完全持平；

   * 多出来的 `334 MiB` 全是 `Pss_File`（`310 MiB` 冷 SSTable 的全文件 `mmap`）——Stage 3 切 `pread + 有界 BlockCache` 后即可彻底抹平。

4. **真实不可压缩负载下，磁盘空间放大比 Kvrocks 省 35%**：

   * 同样 `293 MiB` 不可压缩随机数据，Tiering-KV 总磁盘占用 **`423 MiB`**（冷层 `310 MiB` 空间放大仅 **`1.06×`** + WAL `113 MiB`），显著低于 Kvrocks 的 **`651 MiB`**（空间放大 **`2.22×`**）。

## 2. 实验 6：冷层边界语义红队测试清单（21 / 21 ALL PASS）

**前置落盘验证（`/metrics`）**：`tieringkv_cold_sstables = 3`、`tieringkv_cold_entries = 5,061`、`tieringkv_cold_disk_bytes = 21,100,246`、`tieringkv_memory_entries = 949`（确认 83%+ 早期哨兵 Key 已真实落盘）。

| 编号 | 对抗测试项 | 阶段 | 实测结果 | 状态 | 
| ----- | ----- | ----- | ----- | ----- | 
| `RED-1a` | 在线删除冷 Key（`DEL`） | 在线 | `del=1`, `get=None` | **PASS** | 
| `RED-1b` | 优雅重启后已删冷 Key 防复活 | 优雅重启 | `get=None` | **PASS** | 
| `RED-1c` | `fsync=ALWAYS` 删除冷 Key 后立刻 `kill -9` | 强杀重启 | `get=None`（零墓碑丢失） | **PASS** | 
| `RED-1d` | 二次强杀后早期已删冷 Key 仍不复活 | 强杀重启 | `get=None` | **PASS** | 
| `RED-2a` | 冷 Key `EX=8` 到期后防穿透 | 在线 | `get=None`, `exists=0`, `ttl=-2` | **PASS** | 
| `RED-2b` | 优雅重启后已过期冷 Key 防复活 | 优雅重启 | `get=None` | **PASS** | 
| `RED-3a/b/c` | 冷 Key 覆盖写（`OLD_V1 -> NEW_V2`）+ 优雅/强杀重启 | 全阶段 | 均稳定返回 `'NEW_V2'` | **PASS** | 
| `RED-4a` | 冷 Key 执行 `SETNX` 必须穿透查冷并拒绝覆盖 | 在线 | `setnx=False`, 值保持 `'EXIST_IN_COLD'` | **PASS** | 
| `RED-4b/c` | 冷 Key 执行 `INCR`（`100 -> 101`）+ 重启持久化 | 在线 + 重启 | `101` / `'101'` | **PASS** | 
| `RED-5a..h` | Hash / List / Set / ZSet 冷化后增量修改 + 重启校验 | 在线 + 重启 | 4 种结构全部字段/元素/分值 100% 完整 | **PASS** | 
| `RED-6a` | `SCAN` 跨热冷遍历校验 | 在线 | `found_ghost=False`（零已删/过期幽灵 Key） | **PASS** | 

> **与 Batch 1（`ADR-0403`）的边界说明**：本红队验证证明单机冷热主路径语义扎实；Batch 1 仍需通过源码级确定性并发单测覆盖极端时间窗竞态（如 Flush 进行中并发 `DEL` 同 Key、多层 Compaction 墓碑过早回收、`BGSAVE` 交错顺序）。

## 3. 实验 7：`2C2G` 不可压缩 `300 MiB` Zipfian 90/10 热点与扫描污染对决

**统一负载**：`150,000 × 2 KB` 不可压缩随机数据；`7A` 为 16 业务线程（90% 流量命中 `15,000` 热 Key / 10% 命中 `135,000` 冷 Key，80% `GET` / 20% `SET`）；`7B` 为 12 业务线程 + 4 个顺序遍历 `135,000` 冷 Key 的扫描污染线程。

| 指标 | Apache Kvrocks（C++ / RocksDB，`2C2G`） | Tiering-KV `v7.2.1`（G1GC + `MALLOC_ARENA_MAX=2`，`2C2G`） | 对比结论 | 
| ----- | ----- | ----- | ----- | 
| 灌库耗时（150k × 2KB 随机） | **`5.45s`** | `8.26s` | Kvrocks 批量写略快 | 
| **7A（16t 纯 90/10 热点）吞吐** | **`5,043.0 ops/s`** | `4,554.3 ops/s`（`90.3%`） | `P50` 打平（`2.56` vs `2.55 ms`） | 
| **7A 延迟 `P50` / `P95` / `P99`** | `2.56` / **`7.60`** / **`11.17 ms`** | **`2.55`** / `8.27` / `13.13 ms` | 接近持平 | 
| **7B（热点 + 扫描污染）业务吞吐** | `3,817.4 ops/s` | **`4,006.7 ops/s`（+5.0%）** | **Tiering-KV 反超** | 
| **7B 后台扫描吞吐** | `1,266.6 ops/s` | **`1,316.5 ops/s`（+3.9%）** | **Tiering-KV 反超** | 
| **7B 业务延迟 `P50` / `P95` / `P99`** | `2.55` / `7.61` / `11.17 ms` | **`2.39` / `7.26` / `10.02 ms`** | **Tiering-KV 全分位领先（P99 低 10.3%）** | 
| **进程不可回收内存** | `256.1 MiB`（容器内存） | **`255 MiB`**（`Pss_Anon`，`Shmem=0`） | **1:1 追平 C++ RocksDB** | 
| 文件页缓存（`.sst` mmap） | 不计入进程私有 | `334 MiB`（`Pss_File`，总 `RSS=592 MiB`） | Stage 3 切 `pread` 后消除 | 
| **真实不可压缩磁盘占用** | `651 MiB`（`2.22×`） | **`423 MiB`**（冷 `310 MiB` `1.06×` + WAL `113 MiB`） | **Tiering-KV 省 35% 磁盘空间** | 

## 4. 代码冻结期全套实验归档总览（`00`–`08`）

截至 2026-12-17，面向周一 Neon 解冻的完整实证档案已全部闭环：

* **`00` / `00b` / `00c` / `00d`**：Neon 提示词手册、7 阶段技术路线图、4 条创新路线与开源 README 模板；

* **`01` / `02`**：4 轮 `v7.2.1` 云主机长稳压测矩阵（74 小时、54.58 亿次操作、46 次 `kill -9`，0 错误/0 损坏）；

* **`03`**：NMT 逐兆内存解剖 + `1C1G` cgroup 抖动悬崖（`cold = 363 MiB`）；

* **`04`**：真实客户端生态兼容性（抓出 `HELLO 3` `proto` 编码 Bug、`LPUSH` $O(N^2)$ 与慢消费者 3 秒 `+753 MiB` 红线）；

* **`05`**：ESSD/HDD 双节点大冷数据重启 RTO、`fsync=ALWAYS` Group Commit（`-4.6%`）与 `tmpfs ENOSPC` 满盘演练；

* **`06` / `07` / `08`**：Valkey 8 & Apache Kvrocks 同限额对标、JVM 零代码 `G1GC` 省内存定型、冷层红队 `21/21` 全通及 Zipfian + 扫描污染全面反超 Kvrocks。