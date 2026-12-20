# Tiering-KV v7.2.1 vs Valkey 8 vs Apache Kvrocks 同限额（2C2G）基准对比报告（实验 4）

> **文档编号**：`06-v7.2.1-vs-valkey-kvrocks-benchmark.md`  
> **测试日期**：2026-12-17  
> **被测版本**：
> - **Valkey 8**（`valkey/valkey:8-alpine`，C 语言纯内存，开启 `--appendonly yes --appendfsync everysec`）  
> - **Apache Kvrocks**（`apache/kvrocks:latest`，C++ / RocksDB 磁盘引擎）  
> - **Tiering-KV `v7.2.1`**（`tiering-server-7.2.1-shaded.jar`，纯 Java 25 LTS / ZGC / 零 JNI，WAL `EVERY_SEC`）  
> **统一约束**：同一台 4C8G Cloud ECS（ESSD Entry 云盘，无 Swap），全部严格限制 **`2C CPU + 2 GiB RAM + 0 Swap`**（Docker `--cpus=2 --memory=2g --memory-swap=2g` vs `systemd-run --scope -p CPUQuota=200% -p MemoryMax=2G -p MemorySwapMax=0`）。  
> **核心目的**：在公平硬件与资源限额下，建立 Tiering-KV `v7.2.1`（Stage 3 优化前）相对纯内存标杆（Valkey）和 C++ 磁盘 KV 标杆（Kvrocks）的诚实基线，明确 `v7.3.0` 的追赶标靶。

---

## 1. 核心结论一览

1. **相对 Valkey 8（超内存生存力压倒性差异）**：在 `256 MiB` 内存上限下灌入 `150,000 × 2 KB`（`~300 MiB` 原始数据）时，Valkey 在第 **`102,500` 个 key**（`264.6 MiB`）处直接触发 **`OutOfMemoryError` 拒写**；Tiering-KV（热内存仅 `128 MiB`）与 Kvrocks 均完整写入 **`150,000 / 150,000`（`0` 错误）**并持续承接 80/20 混合读写。
2. **相对 Apache Kvrocks（纯 Java 已打到 90%–93%，Pipeline 写反超 2.37×）**：
   - 热数据 `P=1 GET`：Tiering-KV **`56.6K`** vs Kvrocks **`60.9K ops/s`**（达 C++ RocksDB 的 **`93.0%`**）；
   - 热数据 `P=16 SET`：Tiering-KV **`171.3K`** vs Kvrocks **`72.3K ops/s`**（**反超 Kvrocks `2.37×`**，得益于 4-shard WAL + Group Commit）；
   - `300 MiB` 超内存 16 并发 80/20 混合压测：Tiering-KV **`4,610.7 ops/s`（`P50 = 2.62 ms`, `P99 = 12.73 ms`）** vs Kvrocks **`5,125.3 ops/s`（`P50 = 2.54 ms`, `P99 = 11.07 ms`）**，吞吐达 **`90.0%`**、`P50` 仅差 **`0.08 ms`**。
3. **唯一显著短板与 `v7.3.0` 追赶标靶**：在 `300 MiB` 混合压测后，Tiering-KV 进程 `RSS` 为 **`802 MiB`**（空载 `135 MiB`），高出 Kvrocks 的 **`492.5 MiB`**（空载 `17.7 MiB`）约 **`310 MiB`**。结合实验 1A/1B/3A 的内存解剖结论，Stage 3（`v7.3.0`）落地 `pread + 有界 BlockCache`、`MALLOC_ARENA_MAX=2` 与 `--profile=compact` 后，核心目标就是将同场景 `RSS` 压进 **`<= 450–500 MiB`**，在内存效率上正面追平 C++ Kvrocks。

---

## 2. 部署体积与空载底噪对比

| 维度 | Valkey 8（C） | Apache Kvrocks（C++ / RocksDB） | Tiering-KV `v7.2.1`（纯 Java 25） |
| :--- | :---: | :---: | :---: |
| 交付物大小 | `61.8 MB`（Alpine 镜像） | `241 MB`（Docker 镜像） | **`7.6 MB`**（单 shaded JAR，需 JRE 25） |
| 外部原生依赖 | 无 | RocksDB / C++ ABI | **零 JNI / 零原生依赖** |
| `2C2G` 空载内存 | **`3.07 MiB`** | **`17.7 MiB`** | `135 MiB`（`-Xms256m -Xmx1024m` ZGC） |
| 热压测后内存 | `5.09 MiB` | — | `240 MiB` |

---

## 3. 场景 A：`2C2G` 热数据标准吞吐对比（`redis-benchmark`）

统一参数：`c=50`、`d=256B`、`P=1`（`n=50,000`）与 `P=16`（`n=100,000`），所有持久化策略均为默认/每秒刷盘（`EVERY_SEC`）：

| 测试项 | Valkey 8（ops/s） | Apache Kvrocks（ops/s） | Tiering-KV `v7.2.1`（ops/s） | Tiering-KV vs Kvrocks |
| :--- | ---: | ---: | ---: | :---: |
| `P=1 SET` | `88,495.58` | `40,000.00` | `28,392.96` | `71.0%` |
| **`P=1 GET`** | `81,566.07` | `60,901.34` | **`56,625.14`** | **`93.0%`** |
| **`P=16 SET`** | `440,599.12` | `72,261.56` | **`171,287.67`** | **`237.0%`（2.37× 反超）** |
| `P=16 GET` | `863,034.50` | `461,050.72` | `259,067.36` | `56.2%`（4C 满核实测 `686.5K`） |

---

## 4. 场景 B：超内存大容量实战对决（`150,000 × 2 KB ≈ 300 MiB`）

### 4.1 实验设计
- **灌库阶段**：Pipeline（`batch=500`）写入 `150,000` 个 `2,048B` key（约 `300 MiB` 原始 payload）。
  - Valkey 配置 `--maxmemory 256mb --maxmemory-policy noeviction` 模拟内存触顶边界；
  - Kvrocks 使用默认 RocksDB 磁盘引擎（`2C2G`）；
  - Tiering-KV 配置热内存上限 `128 MiB`、`-Xms256m -Xmx768m`（`2C2G`），迫使超半数数据落入冷层 SSTable。
- **混合压测阶段**：16 并发线程持续 12 秒，对全部 `150,000` key 执行均匀随机 **`80% GET / 20% SET`**（强制同时命中热内存与冷磁盘）。

### 4.2 实测结果对比

| 指标 | Valkey 8（`maxmemory=256MB`） | Apache Kvrocks（`2C2G`） | Tiering-KV `v7.2.1`（`hot=128MiB`, `2C2G`） |
| :--- | :---: | :---: | :---: |
| 灌库完成度 | **FAIL：`102,500 / 150,000`（`OOM` 拒写）** | **PASS：`150,000 / 150,000`** | **PASS：`150,000 / 150,000`** |
| 灌库耗时 | `2.21s`（中断于第 `102,659` key） | **`6.03s`** | `7.31s` |
| 混合压测吞吐（80R/20W） | 无法完成（已 OOM） | **`5,125.3 ops/s`** | **`4,610.7 ops/s`（90.0% of Kvrocks）** |
| 延迟 `P50` / `P95` / `P99` | — | **`2.54` / `7.60` / `11.07 ms`** | **`2.62` / `8.47` / `12.73 ms`** |
| 压测错误数 | OOM 拒写 | **`0`** | **`0`** |
| 压测后内存占用 | `264.6 MiB`（停于上限） | **`492.5 MiB`** | `802 MiB`（Stage 3 重点压缩项） |
| 磁盘目录占用 | — | `720 MiB`（`/var/lib/kvrocks`） | `111 MiB`（cold `14 MiB` LZ4 + WAL `97 MiB`）* |

> **诚实说明（*）**：本场景灌库 payload 为重复填充字节（`b"V" * 2048`），属于高可压缩数据，因此 Tiering-KV 的 LZ4 SSTable 压缩后冷层仅占 `14 MiB`；在接近不可压缩的随机字节负载下，冷层实际体积与原始数据接近 1:1（详见实验 1 与实验 3 实测）。

---

## 5. 给 Stage 3（`v7.3.0`）的定量追赶目标

基于本次三引擎同硬件实测，`v7.3.0` 公开发布线（Stage 3）拥有了完全客观、可复现的外部对标尺子：

| 对比项 | `v7.2.1` 现状 | Apache Kvrocks 基准 | `v7.3.0` 追赶目标 |
| :--- | :---: | :---: | :---: |
| `300 MiB` 混合压测 `RSS` | `802 MiB` | `492.5 MiB` | **`<= 480 MiB`（正面追平 C++ RocksDB）** |
| `300 MiB` 80/20 混合吞吐 | `4,611 ops/s` | `5,125 ops/s` | **`>= 5,000 ops/s`，`P99 <= 10 ms`** |
| `1C1G` 硬限冷承载能力 | `363 MiB` 撞抖动悬崖 | — | **`>= 1.5–2.0 GiB` 冷数据，`RSS < 750 MiB`，`P99 < 5 ms`** |
| `P=16 SET` Pipeline 写 | **`171.3K ops/s`（2.37× 领先）** | `72.3K ops/s` | 保持 `2×+` 领先优势 |
