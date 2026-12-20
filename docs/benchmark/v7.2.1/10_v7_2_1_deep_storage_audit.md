# Tiering-KV v7.2.1 存储引擎深水区审计报告：WAF/SAF、Bit-Rot 容错、BloomFilter、虚拟线程与并发事务（实验 10–14）

> **文档编号**：`10-v7.2.1-deep-storage-audit.md`  
> **测试日期**：2026-12-17  
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / `MALLOC_ARENA_MAX=2` + `G1GC`）  
> **测试环境**：4C8G Cloud ECS（ESSD Entry 云盘，无 Swap）  
> **核心目的**：跳出常规吞吐压测，直击存储引擎最难伪造的 5 项深水区硬指标——写/空间放大与墓碑空间回收、冷数据比特翻转（Bit-Rot）与 WAL 撕裂写（Torn Write）容错、BloomFilter 负查询穿透、JDK 25 `VirtualThreadPinned` 核验、以及并发 `MULTI/EXEC` 守恒与在线 `BGSAVE` 抖动。

---

## 1. 核心结论一览

| 实验编号 | 深水区审计项 | 实测结果 | 评级 / 工程结论 |
| :---: | :--- | :--- | :---: |
| **实验 10** | 高频覆盖写（5 轮 `244 MiB`）WAF / SAF 与 90% 删除回收 | `WAF = 4.22×`，稳态 `SAF ≈ 2.1×`；90% 删除后冷层仍占 `50.7 MiB`（`sst=1` 未触发墓碑回收） | **WAF 健康 / 发现空间回收优化点** |
| **实验 11A** | 冷层 `.sst` 中间 1 字节静默翻转（Bit-Rot） | 重启立即抛出 `ColdCorruptionException: block v2 checksum mismatch` 拒绝启动 | **PASS（零静默脏数据，Fail-Stop）** |
| **实验 11B** | `kill -9` 后 WAL 尾部硬截断 17 字节（Torn Write） | 正常重启，精准丢弃半条撕裂尾部记录，前 **`499 / 500` 完好恢复、`0` 损坏** | **PASS（教科书级 WAL 容错）** |
| **实验 12** | JDK 25 JFR 真实高压混合负载 `VirtualThreadPinned` | `59,981` ops 混合负载下 **`VIRTUAL_THREAD_PINNED_EVENTS = 0`** | **PASS（满足 0 Pinning 红线）** |
| **实验 13** | BloomFilter 50,000 次 100% 不存在 Key 负查询 | `5,390.6 ops/s`，`P50 = 1.156 ms`，**真实磁盘读 `disk_read = 0.0 KiB`** | **PASS（100% 拦住缓存穿透）** |
| **实验 14A** | 16 线程 4,800 次并发 `MULTI/EXEC` 账户转账 | `4,800 / 4,800` 成功（`0` err），10 账户总额 **`100,000 == 100,000` 严格守恒** | **PASS（零并发丢更新）** |
| **实验 14B** | 5K ops/s 业务流量中在线触发 `BGSAVE` | `BGSAVE` 异步 `8.22 ms` 返回 `True`，期间前台稳跑 `5,004 ops/s`、`P99 = 5.87 ms` | **PASS（在线快照几乎无感）** |

---

## 2. 实验 10：高频覆盖写 WAF/SAF 与 90% 批量删除空间回收

配置：`memory.limit=8MiB`，有效工作集 `25,000 × 2 KB = 48.8 MiB`（不可压缩随机字节），连续全量覆盖写 5 轮（累计逻辑写 `244.1 MiB`），通过 `/proc/<pid>/io` 采集进程真实落盘 `write_bytes`：

| 阶段 | 累计逻辑写入 | 有效活数据 | `cold` 磁盘占用 | `wal` 占用 | 累计磁盘写 `write_bytes` | 实测 `WAF` | `sst` / `comp` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| Round 0 | `48.8 MiB` | `48.8 MiB` | `47.4 MiB` | `64.8 MiB` | `152.7 MiB` | `3.13×` | `7` / `0` |
| Round 1 | `97.7 MiB` | `48.8 MiB` | `99.5 MiB` | `49.0 MiB` | `380.4 MiB` | `3.90×` | `8` / `1` |
| Round 2 | `146.5 MiB` | `48.8 MiB` | `98.7 MiB` | `32.6 MiB` | `594.4 MiB` | `4.06×` | `8` / `2` |
| Round 3 | `195.3 MiB` | `48.8 MiB` | `108.7 MiB` | `16.9 MiB` | `823.1 MiB` | `4.21×` | `9` / `3` |
| Round 4 | `244.1 MiB` | `48.8 MiB` | `106.9 MiB` | `64.4 MiB` | `1,030.9 MiB` | **`4.22×`** | `9` / `4` |
| **删除 90% 后（+2s）** | — | **`4.9 MiB`** | **`50.7 MiB`** | `64.4 MiB` | — | — | `1` / `5` |
| 追加 5K 写后（+4s） | — | `~14.7 MiB` | **`57.4 MiB`** | `16.9 MiB` | — | — | `3` / `5` |

### 工程发现
- **覆盖写放大受控**：包含 WAL + Flush + Compaction 的综合写放大稳定在 **`4.22×`**，空间放大稳定在 **`2.0–2.2×`**，未出现失控膨胀。
- **隐藏优化点（大面积删除后的死空间滞留）**：删除 90% key（有效活数据仅 `4.9 MiB`）后，底层单 SSTable 仍滞留 **`50.7 MiB`** 未自动缩容（墓碑在热层未随单文件触发底层合并，且后续 `sst=3` 尚未触达合并文件数阈值）。建议在 Stage 3/6 补充 **「墓碑比例触发 Compaction（Tombstone-Ratio Trigger）」** 或 `COMPACT` 运维命令。

---

## 3. 实验 11：Bit-Rot 比特翻转与 WAL 尾部撕裂写容错

### 3.1 实验 11A：冷层 `.sst` 1 字节静默损坏注入
- 构造：写入 `4,000 × 4 KB` 确定性 SHA-256 校验块落冷，停服后将 `00000001.sst`（`128,419 B`）正中间 `offset=64209` 处的 `0x08` 翻转为 `0xf7`。
- 结果：重启时立即触发 **`io.tieringkv.storage.cold.ColdCorruptionException: block v2 checksum mismatch`** 拒绝启动（Fail-Stop），**零静默脏数据返回**。
- **架构联动提示**：这同时解释了实验 3A 启动全量扫 SSTable 的原因；Stage 3 切 `pread` 懒加载后，需保留「冷读路径按 Block 实时校验 Checksum」，在维持零静默损坏的同时将启动 RTO 压回秒级。

### 3.2 实验 11B：WAL 尾部 17 字节掉电撕裂写注入
- 构造：`fsync=ALWAYS` 写入 `500` 条记录后 `kill -9`，将 `wal/shard-03/000001.log` 尾部硬截断 17 字节（`33,250 → 33,233 B`）。
- 结果：正常重启，`WAL recovery: shards=4 backend=nio preallocate=false scanned=499 applied=499 segments=4`，校验 `500` 条记录得到 **`ok=499, missing=1, corrupt=0`**——精准丢弃唯一一条撕裂尾记录，其余 100% 完好。

---

## 4. 实验 12 & 13：JDK 25 虚拟线程核验与 BloomFilter 负查询穿透

- **实验 12（JDK 25 JFR）**：在 16 并发混合热冷负载（`59,981` ops，`~4,799 ops/s`，`32 MiB` 热限 + `60 MiB` 数据集）期间采集 12s JFR profile，实测 **`jdk.VirtualThreadPinned = 0`**，符合全局零 Pinning 红线。（注：本次命令行 `jfr print` 未提取到 `ExecutionSample` 帧，后续可在 Stage 3 调优时用 `jcmd JFR.dump` 单独导出火焰图。）
- **实验 13（BloomFilter 负查询穿透）**：在 9 个冷 SSTable（`106.9 MiB`）状态下，8 线程并发查询 `50,000` 个完全不存在的随机 key，实测 **`5,390.6 ops/s`**、`P50 = 1.156 ms`、`P99 = 5.684 ms`，**真实磁盘读 `disk_read = 0.0 KiB`**，证明冷层 BloomFilter 100% 拦截了无效穿透 I/O。

---

## 5. 实验 14：高并发 `MULTI/EXEC` 原子守恒与在线 `BGSAVE` 抖动

- **14A（并发转账守恒）**：10 个账户初始各 `10,000`（总额 `100,000`），16 线程并发执行 `4,800` 次 `MULTI / DECRBY / INCRBY / EXEC` 随机转账，结果 **`ok=4,800/4,800`、`err=0`、最终总余额 `sum = 100,000`（`PASS = True`）**，高并发下零丢更新。
- **14B（在线 `BGSAVE` 抖动）**：8 线程持续 `5,004.3 ops/s` 业务流量期间执行 `BGSAVE`，命令 **`8.22 ms`** 异步返回 `True`，全程业务延迟保持 **`P50 = 1.29 ms`、`P99 = 5.87 ms`、`max = 31.56 ms`**，前台几乎无抖动。
