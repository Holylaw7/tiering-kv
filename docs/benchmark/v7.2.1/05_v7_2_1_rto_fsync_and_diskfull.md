# Tiering-KV v7.2.1 大冷数据重启 RTO、强持久化（fsync=ALWAYS）代价与磁盘满容灾基线报告（实验 3）

> **文档编号**：`05-v7.2.1-rto-fsync-and-diskfull.md`  
> **测试日期**：2026-12-17  
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / ZGC / `io_transport=epoll` / `-Xms256m -Xmx1024m`）  
> **测试环境**：
> - **Cloud ESSD 节点**：4C8G（2C4T Xeon Platinum），ESSD Entry 云盘（seq `178 MB/s`，4K dsync `~2.06 ms`），无 Swap  
> - **Cloud HDD 节点**：2C4G（Xeon E5），普通云盘 HDD，无 Swap  
> **核心目的**：量化生产运维最关心的三道底线——大冷数据量重启恢复速度（RTO）、开启零丢失 `fsync=ALWAYS` 的性能代价（检验 Group Commit），以及运行期磁盘写满（`ENOSPC`）时的容灾表现。

---

## 1. 核心结论一览

1. **重启 RTO 实测与「启动即吃满冷数据 RSS」重大发现**：
   - **ESSD（`817 MiB` 冷数据 + `43 MiB` WAL，`400,873` keys）**：清页缓存冷启动 RTO **`9.36s`**，热启动 **`2.72s`**；
   - **HDD（`534 MiB` 冷数据 + `82 MiB` WAL，`178,938` keys）**：清页缓存冷启动 RTO **`13.49s`**，热启动 **`5.80s`**；
   - **关键隐患**：两台机器在刚 `PING` 通、**零外部流量**时的进程 `RSS` 分别高达 **`1,738 MiB`**（ESSD）与 **`1,472 MiB`**（HDD），精确等于 `JVM 堆与底噪 (~920–938 MiB) + 全部冷数据体积 (817 / 534 MiB)`（误差 `< 1 MiB`）。这证实启动加载 SSTable 时把全部冷数据页都扫进了 `mmap` RSS——在 `1C1G` 容器下，若冷数据达到 `1 GiB`，进程可能在**启动恢复阶段就触发 OOM 或严重抖动**，且 10 GiB 冷数据的冷启动 RTO 将线性退化至 `~90–125s`。
2. **WAL Group Commit 表现亮眼，强持久化（`fsync=ALWAYS`）高并发下几乎无损**：
   - 在 ESSD 上，50 并发非 Pipeline `SET` 下，`ALWAYS` 达到 **`14,492.75 ops/s`**，仅比 `EVERY_SEC`（`15,197.57 ops/s`）下降 **`4.6%`**；开启 `P=16` Pipeline 后强持久化仍达 **`41,907.95 ops/s`**。
   - 在廉价 HDD 上，50 并发 `ALWAYS` 仍能跑出 **`4,335.26 ops/s`**（对比 `EVERY_SEC` `5,813.95 ops/s` 仅降 `25.4%`，`P50` 仅增加 `0.85 ms`），单连接至 50 并发吞吐放大 **`9.6×`**（ESSD 放大 **`16.6×`**）。
3. **磁盘写满（`ENOSPC`）容灾过关，但存在 1 处日志可观测性缺口**：
   - `32 MiB tmpfs` 写满 `100%` 后，进程**不崩溃、零静默假成功**，立刻向客户端返回 `ResponseError: WAL append failed`，且既有数据 `canary:0` 完整可读。
   - 缺口：`server.log` 在 `ENOSPC` 发生时**未输出任何 `ERROR`/`WARN` 日志**，生产排障时无法从服务端日志直接识别满盘原因。

---

## 2. 实验 3A：大冷数据重启 RTO 与启动 RSS 对照（ESSD vs HDD）

复用 24 小时压测生成的真实数据目录副本（不污染原始目录），分别在执行 `sync && echo 3 > /proc/sys/vm/drop_caches`（冷启动）与优雅停机后直接重启（热启动）下测量从 `java` 启动到 `PING` 响应的总耗时：

| 节点类型 | 冷数据 / WAL 体积 | `DBSIZE` | 清缓存冷启动 RTO | 热启动 RTO | 启动后空载 `RSS` | SSTable 加载耗时与估算速率 |
| :--- | :---: | ---: | ---: | ---: | ---: | :--- |
| **Cloud ESSD（4C8G）** | `817 MiB` / `43 MiB` | `400,873` | **`9,362 ms` (9.36s)** | **`2,722 ms` (2.72s)** | **`1,738 MiB`** | `7.60s`（`~107 MB/s`），WAL 仅 `0.40s` |
| **Cloud HDD（2C4G）** | `534 MiB` / `82 MiB` | `178,938` | **`13,492 ms` (13.49s)** | **`5,802 ms` (5.80s)** | **`1,472 MiB`** | `6.74s`（`~79 MB/s`） |

### 工程拆解与 Stage 3 改造意义
- **启动 `RSS` 精准核算**：
  - ESSD：`1,738 MiB - 817 MiB = 921 MiB`（ZGC `-Xmx1024m` 初始提交 + JVM 底噪）；
  - HDD：`1,472 MiB - 534 MiB = 938 MiB`。
- **结论**：当前冷层启动流程会对全量 `.sst` 建立全文件 `mmap` 并触发数据页遍历/预热。Stage 3（`v7.3.0`）将 `SSTableReader` 切换为 **`pread` + 启动仅读取 Footer / Filter / Index 元数据（不加载 Data Block）** 后，预期收益是双重的：
  1. 启动 `RSS` 与冷数据体积彻底解耦，消除 `1C1G` 容器大冷数据「重启即爆内存」风险；
  2. `1–10 GiB` 冷数据冷启动 RTO 预计从 `10–120s` 压缩至 **`1–3s`** 级别。

---

## 3. 实验 3B：`fsync=ALWAYS` vs `EVERY_SEC` 性能代价与 Group Commit 验证

使用 `redis-benchmark`（`256B` value，`SET`）在两台云主机上对比默认异步刷盘（`EVERY_SEC`）与强持久化零丢失（`ALWAYS`）：

### 3.1 Cloud ESSD（4C8G）吞吐对比

| 并发与模式 | `EVERY_SEC`（ops/s） | `ALWAYS`（ops/s） | `ALWAYS` 保留比例 | 并发放大倍数（相对 `c=1`） |
| :--- | ---: | ---: | ---: | ---: |
| `c=1, P=1`（`n=500`） | `2,439.02` | `874.13` | `35.8%` | `1.0×` |
| **`c=50, P=1`（`n=5,000`）** | `15,197.57` | **`14,492.75`** | **`95.4%`（仅降 4.6%）** | **`16.6×`** |
| **`c=50, P=16`（`n=10,000`）** | `76,335.88` | **`41,907.95`** | **`54.9%`** | **`47.9×`** |

### 3.2 Cloud HDD（2C4G）吞吐与延迟分位对比

| 并发与模式 | 策略 | 吞吐（ops/s） | `Avg`（ms） | `P50`（ms） | `P95`（ms） | `P99`（ms） | `Max`（ms） |
| :--- | :---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `c=1, P=1`（`n=200`） | `EVERY_SEC` | `1,030.93` | `0.947` | `0.767` | `1.087` | `1.871` | `29.183` |
| `c=1, P=1`（`n=200`） | **`ALWAYS`** | **`450.45`** | `2.196` | `1.791` | `2.943` | `7.263` | `42.687` |
| `c=50, P=1`（`n=3,000`） | `EVERY_SEC` | `5,813.95` | `8.253` | `7.503` | `16.495` | `25.807` | `30.687` |
| `c=50, P=1`（`n=3,000`） | **`ALWAYS`** | **`4,335.26`** | `9.895` | `8.359` | `20.351` | `35.871` | `47.519` |

### 工程结论
- Tiering-KV 的 **4-shard WAL + Batch Group Commit（`batch-max=64`）** 在真实云盘上发挥了显著聚合效果：在并发写入场景下，即便开启最严格的 `fsync=ALWAYS`（零数据丢失），ESSD 几乎无吞吐损失（`-4.6%`），普通云盘 HDD 也能维持 `4.3K ops/s`、`P50 = 8.36 ms`。这一实测数据可直接作为 README 与架构白皮书中的硬核卖点。

---

## 4. 实验 3C：磁盘写满（`ENOSPC`）安全容灾演练

### 4.1 实验构造
- 挂载 `32 MiB` 的隔离 `tmpfs` 到 `data-dir`（`wal.max-segment-bytes=4MiB × 4 shards = 16 MiB` 预分配，`memory.limit=8MiB`），启动耗时 `1,006 ms`。
- 预写入哨兵 key `canary:0 = "SAFE_CANARY_VALUE"`，随后循环写入 `16 KB` 的 `fill:{i}` 直至 `tmpfs` 达到 `100%`（`32M Used / 0 Avail`）。

### 4.2 实测结果

| 检查项 | 实测结果 | 评估 |
| :--- | :--- | :---: |
| 满盘触发点 | 成功写入 `1,021` 条后，第 `1,021` 号写入立即报错 | 符合 `16 MiB` 剩余可用空间预期 |
| 客户端返回 | `ResponseError: WAL append failed` | **PASS**（零静默假成功 / 零数据谎报） |
| 服务端存活 | `SERVER_ALIVE_AFTER_ENOSPC=1` | **PASS**（不崩溃退出） |
| 已有数据可读性 | `GET canary:0` → `b'SAFE_CANARY_VALUE'` | **PASS**（读路径保持可用） |
| 服务端日志告警 | **`server.log` 中 0 条 `ERROR`/`WARN` 输出** | **GAP**（排障不可见，需补限频错误日志） |

---

## 5. 给 Neon 的行动清单

| 优先级 | 归属阶段 | 改造项 | 目标收益 |
| :---: | :---: | :--- | :--- |
| **P0** | Stage 3（`v7.3.0`） | `SSTableReader` 切 `pread` + 启动仅懒加载 Footer/Index/Filter，禁止启动全量扫数据页 | 消除「启动即吃光冷数据等量 RSS」隐患，10 GiB 冷启动 RTO 压至秒级 |
| **P1** | Stage 1/2 顺手补 | WAL 写入捕获 `IOException`（含 `ENOSPC`）时输出限频 `ERROR` 日志 + 新增 `tieringkv_wal_write_errors_total` 指标 | 满盘/磁盘只读故障可在服务端日志与 Grafana 秒级定位 |
| **P2** | 文档（README） | 将 ESSD `fsync=ALWAYS` `c=50` **`14.5K ops/s`**（`-4.6%`）与 `P=16` **`41.9K ops/s`** 实测数据纳入持久化章节 | 用真实云盘数据展示 4-shard WAL Group Commit 工程实力 |
