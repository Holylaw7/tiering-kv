# Tiering-KV v7.2.1 云端压测基线与五阶段演进档案（Report 01）

- **文档编号**：`01-v7.2.1-cloud-baseline-and-roadmap.md`
- **记录日期**：2026-12-16
- **覆盖基线**：发布版 `v7.2.1`（`main @ 71dedfa6`），文档治理分支 `develop @ bdce9f74`
- **受众与用途**：供后续编码代理（Neon）直接读取，作为 `PROJECT_STATE.md` 更新、Batch 1–3 加固与 Low-Footprint 内存优化的权威前置实测依据。
- **安全声明**：本文档已脱敏，不含任何服务器 IP、SSH 别名、私钥或凭据，可直接放入仓库或存档目录。

## 1. 产品定位与工程红线

Tiering-KV 的核心演进定位为 **轻量级、低内存占用、Redis 兼容的纯 Java 25 单 JAR 冷热分层 KV 存储引擎**（零 JNI），目标是在普通云主机（`1C2G` / `2C4G` + 云盘）与中小 K8s Pod（`512Mi–1Gi`）上稳定承载 **5–10× 物理内存容量**的冷热数据。

所有后续研发严格遵守以下红线：

- **零一致性妥协**：先写稳定复现失败的证伪单测（`Red → Green`），再做最小化修复。
- **向后兼容**：保持现有 SSTable / WAL / TKCL / TKML / PITR 磁盘格式向后兼容。
- **质量门禁**：`SpotBugs High = 0`、`JaCoCo 4/4`、`Trivy 0-CVE`、`jdk.VirtualThreadPinned = 0`。
- **依赖克制**：`tiering-storage` 严禁引入新的第三方重依赖；严禁在仓库内写入任何服务器 IP、私钥或 SSH 别名。

## 2. 已认证的 v7.2.1 云端长稳基线（双机同参数对照）

两次基线压测采用完全一致的参数：`--mem-limit-mb 256 --xms 1g --xmx 1536m --compaction-rate-mbps 20 --keys 200000 --value-bytes 2048 --threads 8 --write-pct 20 --delete-pct 5 --fsync EVERY_SEC --crash-interval 0 --sample-interval 30`。

| 指标 | Node-A（2C4G + 50G 云 HDD，Swap 0B） | Node-B（4C8G + 40G ESSD Entry，Swap 0B） | 对比与结论 |
| :--- | :--- | :--- | :--- |
| 压测时长与结论 | **24h（`86,400s`）`SOAK_TEST_PASSED`** | **2h（`7,200s`）`SOAK_TEST_PASSED`** | 双机全程零崩溃、零数据损坏 |
| 磁盘底层能力 | 机械云盘（写盘抖动高） | 256 MiB 顺序 `fdatasync` `178 MB/s`，4K `dsync` `~2.06 ms` | ESSD 吞吐与尾延迟优势显著 |
| 总操作数（`totalOps`） | **`1,280,446,395`**（读 `960.3M` / 写 `256.1M` / 删 `64.0M`） | **`324,967,885`**（读 `243.7M` / 写 `65.0M` / 删 `16.3M`） | 24h 突破 12.8 亿次无衰减 |
| 平均吞吐 | `14.8K ops/s`（尾段 `11.7K–19.0K`） | `45.1K ops/s`（尾段 `43.1K–54.0K`） | 4C+ESSD 均速为 2C+HDD 的 **3.05×** |
| 全量校验（`FINAL_VERIFY`） | `checked=200,000`（`live=159,666` / `nil=40,334`），`elapsed=33.04s`，**`err=0 / corr=0`** | `checked=200,000`（`live=159,683` / `nil=40,317`），`elapsed=14.37s`，**`err=0 / corr=0`** | 强一致校验 100% 通过 |
| 前台延迟 `P50 / P99` | `0.34–0.55 ms` / `1.29–2.28 ms`（HDD 刷盘尖刺 `3.56–9.02 ms`） | `0.093–0.105 ms` / **`0.337–0.681 ms`** | ESSD 下 Compaction 期间 P99 稳在 `0.7 ms` 内 |
| Compaction 与限速 | `182` 次，`thr=1,189.7s`（占总时长 `1.38%`） | `45` 次，`thr=599.8s`（占总时长 `8.33%`） | 写入越快，固定 20 MB/s 限速触发越密 |
| 堆外 `direct` 内存 | **`26 MiB`**（`28,033,025 B`，24h 零漂移） | **`42–43 MiB`**（`45,006,849 B`，合并瞬时 `50 MiB`） | **0 字节堆外泄漏**；4C 因 Netty `2×CPU` 缩放多占 `16 MiB` |
| 进程 `rss` 轨迹 | 基线 `2,018 MiB`（`cold=326M`）→ 爬升 `2,630 MiB`（`cold=940M`）→ 合并尖刺 **`2,947 MiB`** → 回落 `2,019 MiB` | 基线 `2,258 MiB`（`cold=324M`）→ 爬升 `2,878 MiB`（`cold=941M`）→ 合并尖刺 **`3,206 MiB`** → 回落 `2,263 MiB` | 两机均呈 `1:1` 冷层 RSS 爬升 + `~930 MiB` 合并双份尖刺 |
| 终态磁盘占用 | `wal=47M` / `cold=325M`（`/` 占 `7%`，余 `47G`） | `wal=149M` / `cold=327M`（`/` 占 `13%`，余 `33G`） | WAL 自动裁剪与冷层空间回收健康 |

## 3. 进行中的第二轮云端压力与崩溃实验（2026-12-16 启动）

### 3.1 Node-B（4C8G ESSD）24h 大冷层高压实验（`--keys 500000`）

- **实验目的**：将冷层有效数据放大 2.5 倍（目标 `~820 MiB–1.4 GiB`），验证多 GB 冷层下的 Compaction 放大、Write Stall 边界与长尾延迟。
- **11 分钟早期实测（重大发现）**：
  - 在 `t=420s..510s`，`sst` 堆积至 **`13` 张**（`cold=1,427 MiB`），前 `690s` 内 `thr` 累计高达 `212.7s`（占比 **`30.8%`**）。
  - 在 `t=510s` 触发明显 **Write Stall（写停顿）**：吞吐骤降至 **`1,652 ops/s`**，**`P99` 冲至 `300.000 ms`**；随后于 `t=540s..690s` 自动恢复至 `32K–37K ops/s`、`P99 0.635–1.040 ms`、`err=0/0 corr=0`。
  - **云主机监控交叉验证**：同期 CPU `72%–79%`、磁盘写入 `38–48 MB/s`（不足 `178 MB/s` 上限的 27%）、写入 IOPS 仅 `120–150`、磁盘读几乎为 `0`、剩余可用内存 `4.7 GiB`。
  - **结论**：此次 `300 ms` 写停顿并非硬件瓶颈，而是静态 `--compaction-rate-mbps 20` 追不上 `~18–20 MiB/s` 的前台刷盘速度所致。

### 3.2 Node-A（2C4G 云 HDD）24h 周期性强杀崩溃恢复实验（`--crash-interval 30m`）

- **实验目的**：保持 `--keys 200000` 安全内存水位，每 30 分钟执行一次 `kill -9`（24h 约 47 次崩溃恢复），专门覆盖 Flush / Compaction / Checkpoint / 墓碑重放窗口。
- **阶段核验**：
  - `crashes=1`（`t=1,964s..2,235s`）：重启恢复并完成首轮 `comp=1`，`ops/s=14.0K–16.2K`，`P99=1.39–2.81 ms`，`err=0/0 corr=0`。
  - `crashes=2`（`t=3,927s..4,197s`）：二次崩溃恢复并完成新一轮 Flush（`sst=2→5`），`ops/s=10.8K–15.9K`，`P99=1.67–5.15 ms`，`direct=26 MiB`，`err=0/0 corr=0`，剩余可用内存 `1.5 GiB`。
- **最终结果待 2026-12-17 13:00–13:30 采集并记入 `Report 02`**。

## 4. 已验证的四大核心优化靶点

1. **冷层全量 `mmap` 导致 RSS 1:1 爬升与 `~930 MiB` 合并双份尖刺**：在 `1C2G` 或 `1Gi` K8s Pod 场景下，冷层一旦超过物理内存极易触发 cgroup OOM Killer。
2. **固定 JVM + 堆 + Netty 底座偏大**：热数据上限 `256 MiB`，但 `rss - cold` 底座达 `1.69–1.93 GiB`；且 Netty 默认 `2×CPU` 缩放使 4C 节点 `direct` 从 `26 MiB` 升至 `42 MiB`。
3. **静态 Compaction 限速引发高压 Write Stall 与 L0 读放大**：`sst` 攒到 10–13 张才消化，静态 `20 MB/s` 在冷层 `>= 1 GiB` 时必然追尾，需升级为 **双信号 + 迟滞区间（Hysteresis）+ AIMD 自适应限速器**（平时 `20 MB/s` 保延迟，积压且盘未满时平滑爬坡至 `60–80 MB/s`，前台 `fdatasync` 飙升或慢盘饱和时自动降速让路）。
4. **跨模型 5 切片只读审计缺陷清零（DeepSeek-V4.1-Flash-1214，2026-12-15）**：
   - Slice B（热路径并发与堆外内存）：**0 P0 / 0 P1**（保持 Non-goal 不动）。
   - 去重后待修复清单已拆分为 3 个门禁批次：Batch 1（4 P0 + 8 P1）、Batch 2（2 P0 + 8 P1）、Batch 3（11 P0 + 14 P1；未接线原型模块 `D#10–#17` 明确延期）。

## 5. 锁定的五阶段演进路线图与验收门槛

| 阶段 | 目标版本 / 标识 | 核心工作内容 | 硬验收门槛 |
| :--- | :--- | :--- | :--- |
| **阶段 1** | Batch 1（`v7.2.2` / `ADR-0403`） | 单机持久化、冷热墓碑/TTL 不变量、BGSAVE 顺序、`TK` 命名空间防崩、停机异常处理（4 P0 + 8 P1） | 每项先 `Red → Green` 证伪单测；CI 全绿；HDD 崩溃恢复复测 `0` 错 |
| **阶段 2** | Batch 2（`v7.2.3`） | RESP 帧与查询缓冲上限、Netty `isWritable()` 字节写背压、复杂类型解码防 OOM、`BLPOP` 断连取消、ACL 修复（2 P0 + 8 P1） | 慢客户端与恶意大包压测不 OOM；CI 全绿 |
| **阶段 3** | Low-Footprint 专项（`v7.3.0` / 对外发布线） | NMT 内存剖析、`SSTableReader` `pread + 定额 BlockCache`（`--cold-io-mode=pread\|mmap`）、提前 L0 合并（`sst >= 4`）、自适应 Compaction 限速、Compact Profile、Slab `MemTable` 评估 | `1C1G` Docker（`--cpus=1 --memory=1g --memory-swap=1g`）稳扛 `>= 1.5–2.0 GiB` 冷数据 2h：`0` OOM、稳态 `rss < 750 MiB`、合并尖刺 `< +100 MiB`、`P99 < 5 ms`；500k keys 消除 `300 ms` Write Stall；通过 DeepSeek 第一轮增量只读复审 |
| **阶段 4** | Batch 3（`v7.3.x` / `v7.4.0`） | 生产 Multi-Raft（`D#1–#9`）与 2PC/RPC 安全可靠加固（11 P0 + 14 P1） | 3 节点 Docker 集群 + 网络分区/故障注入测试全绿 |
| **阶段 5** | 分布式性能专项 | 1PC + Async Commit、LeaseRead / Batch ReadIndex、Raft Pipeline + 异步 Apply、跨 Region Group Commit + Batch RPC | 3 节点 Docker + `tc netem` 真实 RTT 环境下，2PC 延迟与分布式读吞吐较阶段 4 基线显著提升；通过 DeepSeek 第二轮集群复审 |

## 6. 代码冻结期（周四至周日）后续实测文档规划

为避免上下文遗忘并形成可直接喂给 Neon 的完整证据链，后续每完成一项实验独立输出一份编号 Markdown 档案：

- `02-v7.2.1-24h-stress-and-crash-soak.md`：汇总 Node-B 500k keys 24h 与 Node-A `kill -9` 24h 终态数据（周四收菜）。
- `03-v7.2.1-nmt-and-1c1g-oom-baseline.md`：NMT 六项原生内存解剖 + `1C1G` Docker 硬限 OOM 临界点实测（周四）。
- `04-v7.2.1-client-compat-and-ops-ux.md`：`redis-benchmark` / `memtier_benchmark` / `redis-py` 兼容性、Web Console 体检与慢客户端背压实测（周五）。
- `05-v7.2.1-rto-fsync-and-diskfull.md`：大冷层冷启动 RTO、`fsync=ALWAYS` 成本与磁盘写满容错测试（周六）。
- `06-v7.2.1-vs-valkey-kvrocks-benchmark.md`：同规格 `2C2G` Docker 容器下 Valkey / Apache Kvrocks / Tiering-KV 三方同口径摸底对照表（周日）。
