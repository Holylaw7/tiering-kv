# Tiering-KV

> **纯 Java 25 LTS（~7.8 MiB 单 JAR、零 JNI）Redis 兼容（RESP2 / RESP3）冷热分层 KV 存储引擎** — 专为 `512Mi–2Gi` 极低内存容器与 `1C1G–2C4G` 轻量云主机打造，开箱即用零调参承载数倍于物理内存的冷热混合数据且零 OOM。

[![Java](https://img.shields.io/badge/Java-25_LTS-orange.svg)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/Holylaw7/tiering-kv)](https://github.com/Holylaw7/tiering-kv/releases)
[![GHCR](https://img.shields.io/badge/GHCR-amd64%20%7C%20arm64-2496ED.svg)](https://github.com/Holylaw7/tiering-kv/pkgs/container/tiering-kv)
[![Trivy](https://img.shields.io/badge/Trivy-.trivyignore%20%3D%200-brightgreen.svg)](.trivyignore)

| **`512Mi / 1Gi / 2Gi` 零调参 `0 OOM`** | **`8h / 2.80 亿 ops / 15× kill -9`** | **`1.04M ops/s` (`P=16 GET`)** | **`~7.8 MiB` 单 JAR 零 JNI** |
| :---: | :---: | :---: | :---: |
| cgroup v2/v1 Autopilot 自动推导 `-Xmx` 与引擎配额（`Swap=0`） | `1C1G` 混跑 72 万次校验零丢零损零孤儿 `.sst`，`ERROR=0` | `2C2G` 预热稳态 `P99 1.19 ms`；`P=1 SET 63.6K` / `GET 79.7K` | 纯 JDK 25 FFM，无原生编译依赖；配套 Web 管控台与 Operator |

> **当前正式版本**：**`v7.4.0`**（详见 [v7.4.0 发布说明](docs/release/v7.4.0-release-notes.md)），在 `v7.3.5` 极低内存冷热分层底座之上交付可选 AI Agent Memory 适配层（`tiering-agent-memory`：K1 生命周期、K2 分段 HNSW/SQ8、K3 租户硬预算冷段、确定性 `consolidate`、无状态 `/mcp` 与回环 stdio 桥接）与全栈安全/长稳/发布演练门禁闭环（`tiering-cluster` 维持 `Experimental`）。下文所有性能与长稳数据均严格标注实测口径与对应 commit。

---

## 定位与适用边界

### 为什么做 Tiering-KV？

当业务数据量达到内存的数倍时，纯内存引擎（Redis / Valkey）在 `512Mi–2Gi` 小规格容器下很快撞上内存硬限与 OOM；而成熟的 C++ LSM 替代方案（如基于 RocksDB 的 Apache Kvrocks）需要原生构建，并依赖对数十项参数（`write_buffer_size`、`block_cache`、L0 触发阈值、限速器等）的经验调优。

**Tiering-KV** 选择了一条明确的错位工程路线（详见 [产品定位与错位演进战略](docs/planning/product-positioning-and-evolution-strategy.md)）：

- **极低内存容器零调优**：以单 JAR（`~7.8 MiB`、纯 Java 25、零 JNI）开箱接入现有 Redis 客户端（`redis-cli`、`redis-py`、`Jedis`、`Lettuce`、`go-redis`、`ioredis`），通过 cgroup v2/v1 自感知 Autopilot 自动推导堆上限与热冷缓存配额。
- **可预期的小规格长稳表现**：面向 `1C1G` / `1C2G` / `2C4G` 云主机与 `512Mi–2Gi` Kubernetes Pod，在 `Swap=0` 硬限下稳态承载数倍于物理内存的冷热混合负载，同时保留热路径高吞吐与抗扫描能力。
- **清晰的中长期演进主线**：在夯实单机冷热分层底座后，向 **AI Agent 轻量级统一状态与记忆层**（单进程原生提供 KV + TTL + WAL/PITR + 向量检索）与 **Multi-Raft + S3 三级分层强一致存储** 演进。

### 适用场景 vs 不适用场景

| 维度 | 说明 |
| :--- | :--- |
| **明确适用** | 1. 预算受限的轻量云主机（`1C1G` / `1C2G` / `2C4G`）或小规格 Pod（`512Mi–2Gi`），需零调参稳定承载数倍于物理内存的冷热混合数据。<br>2. 希望以纯 Java 25 单 JAR、零 JNI 极简运维，同时开箱获得 RESP2/RESP3 兼容、S3 PITR 灾备、Prometheus 观测与 Web 运维管理平台的中小团队及独立项目。<br>3. 需单机统一承载 KV、TTL、崩溃持久化与轻量向量/多模型状态的边缘服务与 AI Agent 场景。 |
| **不适用（坦诚劝退）** | 1. **极致纯内存单机延迟竞速**：若全部数据可轻松装入内存且对亚百微秒单机纯内存写入延迟有极限诉求，请直接使用 Redis / Valkey。<br>2. **完整 300+ 命令 / Lua 5.1 / 百万元素大 Key**：本引擎当前提供核心命令集，**不支持 Lua 脚本**（`EVAL`/`EVALSHA`/`SCRIPT LOAD` 明确 Fail-Fast 返回 `NOT_AVAILABLE`），复合结构采用整键编解码并设防 OOM 单集合上限（`65,536` 元素 / `16 MiB`）；若重度依赖 Lua（如 Redisson 复杂锁脚本、BullMQ）或百万元素 SubKey Big Key，请直接选用成熟的 **Apache Kvrocks**。<br>3. **现阶段大规模生产多节点分布式集群**：Multi-Raft 集群与跨 Region 2PC 虽已具备代码与 E2E 验证，但仍处于 Stage 4–5 混沌与线性一致性强化阶段，**暂不建议直接用于关键核心的多节点生产交易**。 |

---

## 5 分钟快速开始（Quick Start）

### 方式 1：Docker 一键启动（推荐，`512Mi` 零手动调参）

容器入口 [deploy/Dockerfile](deploy/Dockerfile) 默认以非 root（`10001:10001`）运行，自动启用 `MALLOC_ARENA_MAX=2`、`TIERING_PROFILE=compact` 与 `TIERING_MEMORY_AUTOPILOT=auto`，启动时经 [deploy/resolve-jvm-opts.sh](deploy/resolve-jvm-opts.sh) 读取容器 cgroup v2/v1 限额自动推导 `-Xmx`（**无需手配任何 JVM 内存参数**）：

```bash
# 仅指定容器硬限 --memory=512m --memory-swap=512m（Swap=0），零手动调参一键启动（linux/amd64 & linux/arm64）
docker run -d --name tiering-kv \
  --cpus=1 --memory=512m --memory-swap=512m \
  -p 6379:6379 -p 9100:9100 \
  -v "$(pwd)/data:/app/data" \
  ghcr.io/holylaw7/tiering-kv:v7.4.0
```

<details>
<summary>从源码本地构建 Docker 镜像</summary>

```bash
docker build -f deploy/Dockerfile -t tiering-kv:local .
docker run -d --name tiering-kv \
  --cpus=1 --memory=512m --memory-swap=512m \
  -p 6379:6379 -p 9100:9100 \
  -v "$(pwd)/data:/app/data" \
  tiering-kv:local
```

</details>

### 方式 2：单 JAR 启动与 `redis-cli` 验证

前置要求：**JDK 25 LTS** 与 **Maven 3.9+**（JDK 21 存量环境请切换维护分支 `release/6.9`）。

```bash
# 1. 构建单机 shaded JAR（约 7.8 MiB，纯 Java 25 零 JNI）
mvn -pl tiering-server -am -DskipTests package

# 2. 使用官方启动脚本（自动注入 MALLOC_ARENA_MAX=2、cgroup 自动 -Xmx 与紧凑 GC 参数）
./scripts/tiering-kv.sh --profile=compact

# 或直接运行单 JAR（启用 Linux FFM posix_fadvise 需传 --enable-native-access=ALL-UNNAMED）
java --enable-native-access=ALL-UNNAMED \
  -jar tiering-server/target/tiering-server-7.4.0-shaded.jar \
  --profile=compact --config config/application.yaml
```

使用任意标准 Redis 客户端验证连接、读写与 Autopilot 运行态：

```bash
redis-cli -p 6379 PING
redis-cli -p 6379 SET user:1001 "hello-tiering-kv" EX 3600
redis-cli -p 6379 GET user:1001
redis-cli -p 6379 INFO memory       # 查看 cgroup 限额、Working Set、Autopilot 水位与 BlockCache 碎片率
curl -s http://127.0.0.1:9100/readyz && curl -s http://127.0.0.1:9100/metrics | head -n 20
```

### Web 运维管理平台、Kubernetes Operator 与 Helm 部署

- **Web 运维管理平台（前后端分离控制面）**：[console-web/README.md](console-web/README.md)（Vue 3 + Element Plus + ECharts 6）+ [console-server/README.md](console-server/README.md)（Spring Boot 4.2 + Jackson 3 + MySQL 8），支持 OIDC PKCE SSO、细粒度 API Key、实时 SSE 仪表盘（`/api/v1/stream/dashboard`）、键空间诊断、告警 Webhook、逻辑/物理备份与 S3 PITR。Docker Compose 一键拉起见 [deploy/console/README.md](deploy/console/README.md)：
  ```bash
  cd deploy/console && docker compose up -d --build --wait
  # 访问 http://localhost:8081
  ```
- **Kubernetes Operator & Helm Chart**：标准 Helm v3 全栈模板位于 [deploy/helm/tiering-kv/](deploy/helm/tiering-kv/)（`Chart.yaml` / `values.yaml` / `ServiceMonitor` / `PrometheusRule` / `NetworkPolicy`）；fabric8 Operator 部署清单位于 [deploy/operator/](deploy/operator/)，详见 [Operator 运维指南](docs/operator/operator-guide.md) 与 [Kubernetes 生产部署指南](docs/deployment/kubernetes-production-guide.md)。
- **监控大盘与告警规则**：开箱即用 Grafana 看板与 Prometheus 告警规则见 [deploy/observability/README.md](deploy/observability/README.md)。

![Web 运维管理平台总览](console-web/screenshots/02-dashboard.png)

---

## 核心架构亮点

```text
                    RESP2 / RESP3 Clients (redis-cli / Jedis / Lettuce / redis-py / go-redis)
                                                      │
                                   Netty Epoll / io_uring (cgroup 核数对齐)
                                                      │
                        Pure JDK 25 VarHandle Vyukov MPSC ShardQueue (零锁无外部依赖)
                                                      │
                 ┌────────────────────────────────────┴────────────────────────────────────┐
                 ▼                                                                         ▼
   ┌───────────────────────────┐                                            ┌──────────────────────────────┐
   │  Hot Tier: MemTable       │                                            │  Sharded Async WAL           │
   │  分段 SkipList + 内联 LFU  │─── 异步分批降冷 (Flush) ──────────────────▶│  EVERY_SEC 32×64KiB 1:1 池化  │
   │  TTL / 多模型 / 向量索引   │                                            │  异步段尾滚动 + ENOSPC 自愈   │
   └─────────────┬─────────────┘                                            └──────────────────────────────┘
                 │ Miss
                 ▼
   ┌───────────────────────────────────────────────────────────────────────────────────────────────────────┐
   │  Cold Tier: Immutable SSTable (v1/v2 LZ4) + 懒加载启动 (仅 Footer/Index/Bloom)                         │
   │  • BlockCache: S3-FIFO 字节精确记账 + 2-Hit Doorkeeper + 原生 (long,long) 开放寻址 + 12 档 2KiB 对齐池 │
   │  • Cold I/O : 无状态并发 pread + Java 25 FFM 零 JNI posix_fadvise(DONTNEED) + 前缀区间精准卸压         │
   │  • Compaction: 早期 L0 (sst>=4) + 墓碑占比回收 + 无锁 AIMD 自适应限速 (walFsyncP99 前台主动刹车)        │
   └───────────────────────────────────────────────────────────────────────────────────────────────────────┘
                 ▲                                                                         ▲
                 └───────── cgroup v2/v1 Zero-Config Autopilot（4 级滞回 + 在线无 UAF 缩容）─┘
```

1. **Java 25 FFM 零 JNI `posix_fadvise` + 前缀区间精准卸压（[ADR-0405](docs/adr/ADR-0405-low-footprint-cold-io-and-adaptive-compaction.md) / `9c7bc81e`）**
   - 默认冷读模式切为无状态并发 `FileChannel.read(dst, pos)`（`--cold-io-mode=pread`），彻底告别全文件 `mmap` 导致的数百 MiB RSS 膨胀；启动阶段仅加载 Footer / 扁平 Index / Bloom，冷重启不再全盘扫描 Data Block。
   - 通过 JDK 25 原生 Foreign Function & Memory API 绑定 libc `open`（严格 `firstVariadicArg(2)` 遵守 `amd64/arm64` C 变参 ABI）与 `posix_fadvise(POSIX_FADV_DONTNEED)`，零 JNI、非 Linux 自动降级为 no-op、并发删表 `ENOENT` 静默处理；所有随机读卸压统一收口到异步去重有界队列 `ColdFadviseExecutor`。
   - 针对小容器纯 OS 页缓存触顶（真实工作集安全 `< 80%` 且 `total >= 95%`）场景，采用零额外对象分配的负值编码前缀清理（`enqueueDontNeedPrefix`），仅精准释放最老 `.sst` 前 `32–80 MiB` 将总占用压回退出线，保留其余压缩热表页缓存，避免整表误清造成的冷读抖动。

2. **cgroup v2/v1 内存自感知与 4 级滞回 Autopilot（[ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md)）**
   - 纯 Java 零 JNI `CgroupMemoryDetector` 递归解析 cgroup v2 `memory.{max,high,current,stat}` 与 cgroup v1 层次限额，结合 POSIX [deploy/resolve-jvm-opts.sh](deploy/resolve-jvm-opts.sh) 自动计算 `-Xmx` 与 `MALLOC_ARENA_MAX=2`。
   - `MemoryBudgetPlanner` 严格遵守 7 级配置优先级（`CLI > -D > ENV > YAML 显式项 > Autopilot > Profile > 默认值`），自动划定 `MemTable`、`BlockCache` 与 WAL/工作分片预算。
   - 运行期 `CgroupMemoryAutopilot` 基于 `workingSet = current - inactive_file`（与 K8s 口径一致，规避 ZGC `memfd` 干扰）实施 `NORMAL / ELEVATED / HIGH / CRITICAL` 4 级带滞回与冷却期的闭环控制，在全分条写锁保护下安全在线收缩 `BlockCache` 软上限并回收堆外空闲槽（`P0-10` 零堆外 UAF）。

3. **抗扫描 S3-FIFO 字节缓存 + 零 GC 原生索引 + 12 档内存池对齐（[ADR-0406](docs/adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md) / [ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md)）**
   - `BlockCache` 采用 S3-FIFO 精确字节隔离（`Small 10% / Main 90% / Ghost`）+ 轻量 `ColdReadDoorkeeper` 2-Hit 准入，根治高冷扫并发下的缓存洗池；内部以原生 `(long tableId, long blockOffset)` Backward-Shift 开放寻址表彻底清零 `CacheKey` 对象（活堆对象数 `-55.6%`），`BlockIndex` 扁平化为 4 组原始数组大幅压低冷盘元数据堆占比。
   - `DirectBufferPool` 细化为 12 档含帧头 headroom 的槽位（覆盖 `4,608 B` 等常见 4 KiB 解压块区间）并支持 `2 KiB` 成对装箱，将 `BlockCache` 内部碎片率从 **`~49.5%` 压降至 `9.6%–10.0%`**，同等缓存预算下释放近翻倍有效热块容量。

4. **纯 JDK 25 无锁 MPSC `ShardQueue` + 非阻塞异步 WAL + 自适应 Compaction（[ADR-0405](docs/adr/ADR-0405-low-footprint-cold-io-and-adaptive-compaction.md) / [ADR-0406](docs/adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md) / `9c7bc81e`）**
   - 纯 JDK 25 `VarHandle` 手写 Vyukov 无锁 MPSC `ShardQueue`（零第三方并发库、零 Netty 内部类依赖）搭配显式原子状态机，根除 Lost Wakeup 与空转。
   - `WALShard` 在 `EVERY_SEC` 模式下通过 `32 × 64 KiB`（1:1 池化、按需惰性分配）异步摘离队列与异步段尾 `forceRotate` 彻底消除前台 `command-shard` 同步 `fdatasync` / `forceMetadata()` 阻塞，同时严格保留 `fsync=ALWAYS` 语义、`ShutdownManager` 优雅停机全量 drain + 有界 executor join，以及 `ENOSPC` Fail-Closed 锁存与磁盘恢复自愈。
   - Compaction 采用早期 L0 触发（`sst >= 4`）+ 墓碑占比回收 + 无锁 GCRA AIMD `AdaptiveCompactionRateLimiter`（按 `low/high/critical` 表数水位与前台 `walFsyncP99` 动态退让）。

---

## 经过实测验证的性能与稳定性数据

> **口径与诚实声明**：所有数据均为**阿里云 ECS 真实云盘环境（ESSD / HDD）保守稳态实测值**，严格与历史本机 WSL2 微基准分离。
> - **8 小时混合长跑 Soak** 实测于 **`develop @ 17b9d0e1`**；
> - 发版前在 **`develop @ 9c7bc81e`** 合入 4 项边界加固（异步段尾滚动、`tableSlots volatile`、`FsyncPolicy.NO ENOSPC` 自愈、停机超时有界 join）+ `WAL` 池 1:1 匹配 + 前缀精准 `fadvise` + `CVE-2026-118028` 修复，并在该最终提交上完成 **3 轮双云 `cloud-gate`（27/27 全绿）**、ESSD `P16 SET` JFR 复测与远端 **26/26 CI 全绿**。

### 表 1：极低内存容器零调参矩阵 & 分层压测对照（ESSD，`Swap=0`）

| 场景 / 容器规格 (`Swap=0`) | 引擎与配置 | 吞吐（业务 / 扫描） | `P50 / P99` | 内存占用 (`VmRSS` / `Pss_File`) | 磁盘占用 | `OOM / Err` |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| **零调参 `512Mi` (1C)** · `250 MiB` 不可压缩冷数据 + `8t 90/10` | Tiering-KV Autopilot（自动 `-Xmx215m`, `48M/24M`） | **`7,504.9 ops/s`** | `0.64 / 5.64 ms` | 峰值 `278.0` / 稳态 **`228.2 MiB`** (`24.4M`) | — | **`0 / 0`** |
| **零调参 `1Gi` (1C)** · `380 MiB` 不可压缩冷数据 + `8t 90/10` | Tiering-KV Autopilot（自动 `-Xmx430m`, `128M/64M`） | **`8,864.8 ops/s`** | `0.56 / 4.15 ms` | 峰值 `388.8` / 稳态 **`342.2 MiB`** (`24.4M`) | — | **`0 / 0`** |
| **零调参 `2Gi` (1C)** · `700 MiB` 不可压缩冷数据 + `8t 90/10` | Tiering-KV Autopilot（自动 `-Xmx942m`, `276M/136M`） | **`6,848.1 ops/s`** | `0.79 / 9.69 ms` | 稳态 **`586.3 MiB`** (`24.1M`) | — | **`0 / 0`** |
| **战场 A · `1C1G`**（`380 MiB` `4K` 不可压缩 + `8t 90/10`） | Tiering-KV (`32M BlockCache`, `frag 9.9%`) | **`9,174.9 ops/s`** | **`0.57 / 3.89 ms`** | 稳态 **`335.2 MiB`** (`24.2M`) | **`553.6 MiB`** | **`0 / 0`** |
| ↳ 同场参照（`1C1G`） | Apache Kvrocks (`latest`, C++ / RocksDB) | `9,525 ops/s` | `0.62 / 4.46 ms` | 稳态 `383.0 MiB` | `~880 MiB` | `0 / 0` |
| **战场 B2 · `2C2G` 抗冷扫**（`300 MiB` `2K` + `12t 90/10` + `4t` 全盘扫） | Tiering-KV Autopilot (`auto 136M`, `frag 9.6%`) | **`8,114.1/s`** / `2,768.3/s` | `1.11` / **`6.17 ms`** | 稳态 `452.4 MiB` (`24.4M`) | **`256.9 MiB`** | **`0 / 0`** |
| ↳ 同场参照（`2C2G` 抗冷扫） | Apache Kvrocks (`latest`, C++ / RocksDB) | `9,765/s` / `2,810/s` | `0.95 / 6.20 ms` | 稳态 `~360 MiB` | `~690 MiB` | `0 / 0` |
| **`cloud-gate` `1C1G` 短限门禁**（`380 MiB` 灌写 + 5s 80R/20W） | Tiering-KV 终版 (`develop @ 9c7bc81e`, ZGC `-Xmx512m`) | **`5,015 ops/s`** | `P99` **`3.21 ms`** | 峰值 **`634 MiB`**（3 轮 `3,762–5,015/s`） | — | **`0 / 0`** |

> 同战场 A 条件下，纯内存 `Valkey 8` 推至 `~770–780 MiB` 数据即触发容器 OOM 强杀；Tiering-KV `BlockCache` 内部碎片率实测稳态 `9.6%–10.0%`，`Pss_File` 恒控在 `~24.4 MiB`。详见 [ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md)。  
> *注：表 1 零调参矩阵为不可压缩随机冷数据（最严苛零压缩比场景）下的快速高频压测；在 LZ4 常规可压缩负载与扁平 `BlockIndex` 低元数据占比下，冷盘总容量可随磁盘横向扩展至数倍于容器内存。*

### 表 2：`2C2G` 热内存与写入管线实测（ESSD，`EVERY_SEC`）

| 测试项与口径 | Tiering-KV 实测（稳态） | Apache Kvrocks 参照 | Valkey 8 参照 | 实测基线说明 |
| :--- | :---: | :---: | :---: | :--- |
| **`P=16 GET`**（`2C2G`, `c=50, d=256B` 预热稳态） | **`1,038,284 ops/s`**（`P99 1.19 ms`） | `460K–617K/s`（`11–41 ms`） | `739K/s` | `ADR-0406`（`1f0d25ba`） |
| **`P=1 GET`**（单键 / 10K 键，`2C2G, c=50, d=256B`） | **`79.7K/s`**（`P99 0.76 ms`） / `68.3K–71.4K/s`（`P99 0.87 ms`） | `67.6K/s`（`5.0 ms`） / `70.2K/s`（`4.0 ms`） | `75.9K/s`（`0.94 ms`） / `75.2K/s`（`0.93 ms`） | `ADR-0406`（`1f0d25ba`） |
| **`P=1 SET`**（`2C2G, c=50, d=256B, EVERY_SEC`） | **`63.6K/s`**（`P50 0.34 / P99 5.00 ms`） | `39.0K/s`（`0.51 / 11.0 ms`） | `73.1K/s`（`0.38 / 0.97 ms`） | `ADR-0406`（`1f0d25ba`） |
| **`P=16 SET` 持续写（`20c, 256B, standard 8sh/32M`）** | **`159.0K/s`**（`P99 10.74 ms`, `P99.9 48.69 ms`, **前台 `FileForce=0`**） | — | — | 终版加固 `9c7bc81e` JFR 复测 |
| **`P=16 SET` 持续写（`20c, 256B, compact 4sh/16M`）** | **`157.4K/s`**（`P99 15.16 ms`, `P99.9 52.95 ms`, `max 67.71 ms`） | — | — | 终版加固 `9c7bc81e` JFR 复测 |
| **`redis-benchmark` `P=16 SET`（`50c, 64B`）** | **`223K–232K req/s`**（`100% <= 70–74 ms`） | — | — | 终版加固 `9c7bc81e` 实测 |

### 表 3：8 小时 `1C1G / Swap=0` 混合读写 + 周期强杀长跑 Soak（`17b9d0e1`）

| 观测维度 | 8 小时实测结果（`--profile=compact`，Autopilot 自动 `-Xms64m -Xmx430m`） |
| :--- | :--- |
| **总运行时间与总请求量** | **`8.001h`**（`28,801.9 s`），累计 **`280,187,821 ops`**（读 `221.7M` / 写 `56.1M` / 扫描 `1.85M` / 删 `632K`），均速 **`9,728.1 ops/s`** |
| **延迟表现** | 中位 **`P50 = 0.28 ms`**，**`P99 = 1.46 ms`**（四个 2 小时窗口吞吐与延迟呈水平直线，无衰减漂移） |
| **活体 `kill -9` 崩溃校验** | 每 30 分钟强杀一次共 **`15/15` 次**（重启 RTO `3.24–24.87 s`，P50 `9.44 s`），累计 **72 万次**全量键校验：**`0` 丢失、`0` 陈旧、`0` 损坏、`0` 删除复活、`0` 孤儿 `.sst`** |
| **内存、页缓存与 FD 曲线** | 四个 2 小时窗口 `VmRSS` P50 平直在 **`423–438 MiB`**（终值 `435.7 MiB`，峰值 `544.7 MiB`），`Pss_File` 峰值 **`25.0 MiB`**，`FD` **`25 → 26`**（零泄漏），`oom_kills = 0` |
| **写放大与磁盘回收** | 8 小时累计约 **`220 GiB`** 覆写流量经 Checkpoint WAL 裁剪与 Compaction 稳定回收至 **`1.22–1.32 GiB`** 磁盘水位 |
| **错误与日志洁净度** | `unexpected_err = 0`、`fadvise_err = 0`、`wal_err = 0`、`server.log ERROR = 0 / WARN = 0` |

> **可复现入口与完整归档**：
> - 本机/云端复现指南：[docs/benchmark/reproducible-benchmark-guide.md](docs/benchmark/reproducible-benchmark-guide.md) · 一键长稳浸泡脚本：[scripts/vps-soak-test.sh](scripts/vps-soak-test.sh) · 双云自动化门禁：[scripts/cloud-gate.sh](scripts/cloud-gate.sh)
> - 阶段完整数据与剖析记录：[Stage 3 报告](docs/benchmark/v7.3.0-stage3-report.md) · [ADR-0405](docs/adr/ADR-0405-low-footprint-cold-io-and-adaptive-compaction.md) · [ADR-0406](docs/adr/ADR-0406-stage35-blockcache-wal-p1-and-cold-index-perf.md) · [ADR-0407](docs/adr/ADR-0407-cgroup-autopilot-and-direct-pool-alignment.md) · [v7.2.1 14 篇云端基线与 74h 浸泡归档](docs/benchmark/v7.2.1/01_v7_2_1_cloud_baseline_and_roadmap.md)

---

## 持久性边界、能力成熟度与工程门禁

### 诚实的持久性边界（进程强杀 vs 硬件断电）

Tiering-KV 对不同故障域下的 RPO 边界不做模糊承诺：

| 故障场景 | `wal.fsync-policy: EVERY_SEC`（默认） | `wal.fsync-policy: ALWAYS` |
| :--- | :--- | :--- |
| **进程强杀（`kill -9`） / 容器 OOM 强杀**（OS 页缓存存活） | 已完成 `write()` 到内核页缓存的记录在重启时自动重放；8h Soak 15 次 `kill -9` 覆盖 2.5s 在途窗口 `45,072` 键，实测 **`98.94%`（`44,596`）保留新值、`1.06%`（`476`）原子回退旧值、`0` 撕裂损坏**。 | 每次已确认写入均经 `fdatasync` 落盘，**`RPO = 0`**，已确认写入零丢失。 |
| **宿主机硬件突然断电 / Kernel Panic**（OS 页缓存丢失） | 存在理论 **`RPO <= 1 s`** 的未刷盘窗口（重启后自动截断尾损坏记录并恢复至最后一个完整 CRC32C 帧，零状态撕裂）。 | 依赖底层块设备 / 云盘落盘语义提供强持久 **`RPO = 0`**（需同步开启宿主机持久化磁盘写穿透）。 |

> **磁盘满（`ENOSPC`）行为**：WAL 写路径采用严格 **Fail-Closed** 策略，落盘失败立即锁存错误并拒绝后续写入（绝不静默丢数）；磁盘空间释放后后台探测自动解封自愈（`tmpfs` 真 `ENOSPC` 实测自愈 `~0.30 s`）。

### 子系统成熟度与能力矩阵

| 子系统 / 能力 | 当前状态 | 说明 |
| :--- | :---: | :--- |
| **单机冷热分层 KV（RESP2/3）** | **推荐可用** | String / Hash / List / Set / ZSet / Stream、TTL、Pub/Sub、ACL、TLS、BGSAVE、S3 PITR、cgroup Autopilot |
| **Web 运维管理平台（`console-web` + `console-server`）** | **推荐可用** | Vue 3 + Spring Boot 4.2 + MySQL 8，含 OIDC PKCE SSO、API Key、HA 双副本、备份恢复与审计 |
| **Kubernetes Operator & Helm Chart** | **可用（单机 / HA）** | 经真实 `kind` 多阶段生命周期、备份/恢复与双架构镜像 CI 门禁验证 |
| **多模型（JSON / TimeSeries / Vector HNSW / SQL）** | **可用（单机）** | 均支持持久化与控制台工作台；HNSW 向量支持 SQ8 量化与检查点落盘 |
| **Multi-Raft 集群 & 跨 Region 2PC 事务** | **Experimental** | 已具备协议实现、容器事务栈（[deploy/docker-compose.transaction.yml](deploy/docker-compose.transaction.yml)）与 Jepsen/混沌 CI，将于 Stage 4–5 完成生产级线性一致性与故障恢复收口 |
| **Lua 脚本（`EVAL` / `EVALSHA`）** | **不在规划内** | 明确 Fail-Fast，不引入 Lua 5.1 沙箱 |

### 工程质量护栏（`develop @ 9c7bc81e`）

- **全栈自动化测试**：4 大核心模块（`tiering-protocol / storage / server / cluster`）**`10,957` 项非基准单测 0 失败** + `console-server` **`343` 项单测 0 失败** + `console-web` **`94` 项 Vitest** + **`9` 组 Playwright E2E**（测试口径见 [docs/testing/measurement-conventions.md](docs/testing/measurement-conventions.md)）。
- **覆盖率与静态分析**：合并 JaCoCo **4/4 模块全部达标**（`protocol 93.54%/84.54%`、`storage 85.89%/72.08%`、`server 85.29%/72.08%`、`cluster 90.56%/75.67%`），**`SpotBugs High = 0`**。
- **零 CVE 豁免安全基线**：[`.trivyignore`](.trivyignore) 有效例外条目为 **`0`**（已随 `9c7bc81e` 将 `console-server` `tomcat-embed` 升级至 `11.0.29` 消除 `CVE-2026-118028`），源码扫描与 4 套容器镜像扫描均零 `CRITICAL/HIGH`。
- **双云与远端 CI 门禁**：本地双云 `./scripts/cloud-gate.sh --quick --stage=stage3` 连续 3 轮 **`27/27` 全绿**；GitHub Actions **`26/26` 全绿**（`build 1/1`、`test 16/16` 含三分片单测/`kernel-coverage-gate`/`spotbugs-high`/`security-scan`/`container-image-scan`/`multiarch-build-check`/`docker-compose-{e2e,ha-smoke,oidc-e2e,s3-e2e}`、`transaction-e2e 9/9` 含 `jepsen-e2e`/`block-device-chaos`/`helm-cluster-pitr-kind-e2e`/`operator-kind-e2e`）。

---

## 目录与文档导航

```text
tiering-protocol/              RESP2 / RESP3 零分配编解码
tiering-storage/               WAL、MemTable、SSTable、S3-FIFO BlockCache、FFM fadvise、cgroup Autopilot
tiering-server/                Netty 网络层、MPSC ShardQueue、CommandCatalog、管理 HTTP 与生命周期
tiering-cluster/               Multi-Raft、Region 路由、Percolator 2PC、跨地域复制与 Gateway
tiering-operator/              Kubernetes Operator（fabric8 CRD / Reconciler / 备份 Job）
console-server/                Web 管控台后端（Spring Boot 4.2 + Jackson 3 + Flyway + MySQL 8）
console-web/                   Web 管控台前端（Vue 3 + Vite + Element Plus + ECharts 6）
deploy/                        Dockerfile、resolve-jvm-opts.sh、Helm Chart、Operator 与观测包
scripts/                       启动、构建、云端门禁、基准压测、混沌演练与发布脚本
docs/adr/                      ADR-0001 ~ ADR-0407 架构决策记录
docs/benchmark/                全阶段云端与本机基准归档
```

核心文档入口：
- 动态事实表：[PROJECT_STATE.md](PROJECT_STATE.md) · 产品定位与路线：[产品定位与错位演进战略](docs/planning/product-positioning-and-evolution-strategy.md) · 路线图：[ROADMAP.md](ROADMAP.md) · 变更日志：[CHANGELOG.md](CHANGELOG.md)
- 总体架构：[docs/architecture/overview.md](docs/architecture/overview.md) · 需求规范：[docs/requirements/requirements.md](docs/requirements/requirements.md) · 运维手册：[docs/operations/maintenance-runbook.md](docs/operations/maintenance-runbook.md)
- 控制面文档：[控制面架构](docs/design/console-platform-architecture.md) · [数据模型](docs/design/console-data-model.md) · [REST API](docs/api/console-rest-api.md)
- 演进历史与收尾（含 `v3.7.0` / `v4.1.0` / `v6.x` / `v7.3.5` 等完整里程碑）：[docs/project-history.md](docs/project-history.md) · [docs/review/final-project-closure.md](docs/review/final-project-closure.md)

## 开发与贡献

- **开发流程**：需求 → 源码实勘与 ADR → `Red → Green` 证伪单测 → 全量门禁（单测 / JaCoCo / SpotBugs / `cloud-gate`）→ Conventional Commit。
- **分支策略**：`main`（生产发布）/ `develop`（日常集成）/ `release/6.9`（JDK 21 维护分支）。
- **本地全量测试**：`mvn -Dsurefire.excludedGroups=benchmark test`

详见 [CONTRIBUTING.md](CONTRIBUTING.md) 与 [LICENSE](LICENSE)。
