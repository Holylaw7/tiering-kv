# Tiering-KV 创新突破与差异化战略规划（Route 1–4 深度推演）

* **文档编号**：`00c-tiering-kv-innovation-and-differentiation-plan.md`

* **编制日期**：2026-12-17

* **前置依赖**：衔接 `00b-tiering-kv-technical-roadmap-and-barriers.md`（Stage 1–7 工程底盘）

* **核心决策结论**：**以 Route 3（Zero-Config Autopilot）和 Route 4（AI Agent 记忆/状态底座）为主攻方向，Route 2（S3-FIFO 调度）作为高优内核辅助紧贴落地，Route 1（Ribbon Filter + PGM-Index）作为远期按需辅助挂靠 Stage 6。**

## 1. 四条创新路线的横向推演与取舍依据

| 路线 | 定位角色 | 工程复杂度 | 对现有盘格式影响 | 差异化杀伤力 | 核心取舍理由 | 
| ----- | ----- | ----- | ----- | ----- | ----- | 
| **Route 3：Zero-Config cgroup Autopilot**（零配置自动驾驶） | **第一主攻（内核护城河）** | 中（控制环约 300–500 行，无热路径侵入） | 无 | **极高（全场景通用）** | 痛击 RocksDB / Kvrocks 上百个玄学调优参数的痛点；与 Stage 3 自适应限速天然一体；演示效果极直观（同一镜像扔进 `512Mi / 1Gi / 4Gi` 容器零配置自动最优） | 
| **Route 4：AI Agent / LLM 记忆与状态底座** | **第二主攻（破圈增长点）** | 低–中（主打生态兼容层与场景模板，内核零污染） | 无 | **极高（增量蓝海）** | 存量缓存市场已有 Redis/Kvrocks 盘踞，而 AI Agent 长期记忆与 Tool 缓存正处增量爆发期；复用 RESP 协议可直接承接主流 Agent 框架的 Redis Memory/Checkpointer | 
| **Route 2：S3-FIFO + 成本感知冷热调度** | **高优辅助 #1（紧贴 Route 3）** | 低（纯内存算法 \~200–300 行） | 无 | **高（直接拉升命中率）** | 零盘格式风险，天生克制“扫描污染”和 AI Agent“写完迅速变冷”负载，让 `256 MiB` 热内存多打出 20%–40% 有效命中率 | 
| **Route 1：Ribbon Filter + PGM-Index** | **远期辅助 #2（按指标触发）** | 高（涉及 SSTable 格式与版本演进） | **有（需升级 SSTable 版本）** | 中–高（仅亿级小 Key 显效） | 百万级 Key 下索引内存本就不大，过早投入 ROI 低；设为数据驱动触发项，待冷层冲刺 `20–50 GiB` / 千万级 Key 时在 Stage 6 启用 | 

## 2. 总体推进节奏（嵌入既有七阶段主线）

```
Stage 1–3（底盘与 1C1G 认证）
   └──▶ Innovation Phase A（紧接 Stage 3）：Route 2（S3-FIFO 辅助）+ Route 3（Zero-Config Autopilot 主攻）
           └──▶ Innovation Phase B（破圈发布）：Route 4（AI Agent / LLM 记忆底座生态适配）
                   └──▶ Stage 4–5（分布式加固与混沌/性能突破）
                           └──▶ Stage 6 + Innovation Phase C：深层 Leveled LSM + Route 1（Ribbon Filter / PGM-Index）
                                   └──▶ Stage 7（动态分布式拓扑）

```

## 3. 各阶段详细设计与落地蓝图

### 3.1 Phase A：Route 3（Zero-Config Autopilot）+ Route 2（S3-FIFO 辅助）

**目标**：让 Tiering-KV 成为“扔进任何容器都不需要写调优配置文件、绝不 OOM、抗扫描污染”的冷热 KV 引擎。

1. **cgroup 内存自动感知与安全预算分配（Route 3 核心）**

   * 启动时自动探测容器 `cgroup v2`（`/sys/fs/cgroup/memory.max`）或 `cgroup v1` 配额（宿主机模式则回退至物理可用内存比例），扣除 JVM 固定开销预留后算出**全局可用引擎内存池 `B_total`**。

   * 不再要求用户手动填写 `--mem-limit-mb`、`block-cache-mb`、`compaction-rate-mbps` 等独立静态值；只需一个总开关 `--autopilot=on`（保留手动参数覆写能力）。

2. **双闭环在线内存滑动控制器（Route 3 核心）**

   * 后台控制线程每 `5s` 采样一次（零热路径锁开销）：写速率、冷读 BlockCache 命中率、冷读穿透延迟、GC 停顿占比与当前 `sstCount`。

   * **动态切分 `MemTable` vs `BlockCache` 预算**：

     * 写密集且 Flush 频繁 → 平滑上调 `MemTable` 配额（上限 `50% B_total`），降低写放大；

     * 读密集且冷读 miss 偏高 → 平滑上调 `BlockCache` 配额（上限 `65% B_total`），压低冷读 P99；

     * 每次调整采用 **步长上限（每次 `<= 5%`）+ 迟滞死区**，防止内存配额来回震荡。

   * **联动自适应 Compaction 限速**：直接复用 Stage 3 的 `AdaptiveCompactionRateLimiter`，形成「内存配额 + 刷盘节奏 + 合并速率」统一闭环。

3. **S3-FIFO + 成本感知冷热准入（Route 2 辅助）**

   * 在 `BlockCache` 与热层淘汰路径引入 **S3-FIFO**（Small 队列 10% + Main 队列 90% + Ghost 队列记录近期淘汰指纹）：只读一次的扫描 Key / 过期日志在 Small 队列直接沉冷，绝不污染 90% 的 Main 热区。

   * 结合 **价值密度因子**（访问频率 / 字节大小 / 剩余 TTL 权重），优先把大体积、短 TTL 或低频 Value 沉降到冷层。

**Phase A 硬验收指标**：

* 同一镜像不改任何配置，分别在 `512Mi`、`1Gi`、`4Gi` 三档 Docker 容器下跑混合读写 + 周期性全表 `SCAN` 干扰：`0` OOMKill，热层命中率较传统 LRU 提升 **`>= 15%`**，且自动识别读写切换并在 `60s` 内完成内存配额再平衡。

### 3.2 Phase B：Route 4（AI Agent / LLM 记忆与状态底座）

**目标**：在不污染存储内核的前提下，抢占“AI Agent 长期记忆 / 上下文 / Tool 缓存”增量赛道，拿到第一批真实高频外部用户。

1. **架构红线：内核保持纯 KV，能力通过协议与外围生态交付**

   * 严禁把 LLM SDK、Prompt 逻辑或重型模型推理塞进 `tiering-storage`。

   * 全部通过 **标准 RESP 协议兼容 + 轻量生态适配器 + 开箱即用模板** 实现。

2. **四大落地抓手**

   * **主流框架 Drop-in 兼容性认证**：针对 Python 生态最常用的 Agent 持久化组件（如 LangGraph `RedisSaver` / LangChain `RedisChatMessageHistory` / 常见语义与 Tool Call 缓存库）建立自动化兼容测试套件，确保用户**只改一行 `redis://` 连接串**即可无缝切换，且文档明确列出通过认证的框架与版本清单。

   * **Agent 场景专用预设（`--profile=agent-memory`）**：默认开启 Autopilot + S3-FIFO + 按前缀/租户监控指标（如 `session:*` 热区、`history:*` 自动沉冷 + 长 TTL、`toolcache:*` 压缩存储），专门适配“高频近期对话热读 + 海量历史记录冷存”的典型访问曲线。

   * **1 分钟可跑的杀手级 Demo**：在仓库提供 `examples/agent-memory/`（含 `docker-compose.yml` + Python 示例脚本），直观对比“存 10 万轮 Agent 历史上下文：原生 Redis 吃 `4 GiB` 内存 vs Tiering-KV 跑在 `512Mi` 容器内”。

   * **Web Console 增加场景视图**：在 `console-web` 展示按 Key 前缀聚合的热/冷容量占比与成本节省估算（直击开发者和团队负责人的降本爽点）。

**Phase B 硬验收指标**：

* 至少 2 个主流 Agent 框架的 Redis 存储后端测试 100% 通过；

* 单台 `1C2G` 主机 / `512Mi` 容器稳扛 `100,000+` 轮模拟 Agent 对话历史（冷层 `>= 2 GiB`），热会话读取 `P99 < 2 ms`。

### 3.3 Phase C：Route 1（Ribbon Filter + PGM-Index，远期按指标触发）

**触发条件（满足任一再启动，绝不过早优化）**：

1. 进入 Stage 6 大容量深层 LSM（单机目标 `20–50 GiB` 冷数据、千万级以上 Key）；

2. 实测监控指标 `sstable_index_and_filter_bytes` 超过总进程 RSS 的 **`15%`**。

**分步实现策略**：

* **第一步（低风险高确定性）**：引入 **Ribbon Filter** 替代传统 BloomFilter（同等假阳率省 `25%–30%` 过滤器内存），通过 SSTable Format Version 递增保证旧文件只读兼容。

* **第二步（按需启用）**：对连续/单调有序 Key 段（如时间序列、雪花 ID、会话流水号）在 Compaction 落盘时构建轻量 **PGM-Index**（分段线性近似模型，纯 Java `double[]` 紧凑数组、零 GC），以误差界 `epsilon` 保证 `O(log epsilon)` 精确二分定位，将 Block Index 内存压低至传统索引的 `1/5–1/10`。

## 4. 风险防线与反踩坑准则

1. **绝不把离线训练 / 重型神经网络放进读写热路径**：所有在线算法必须满足纯 Java 无外部依赖、确定性内存上界、微秒/纳秒级执行或异步秒级调度。

2. **Autopilot 必须支持“一键回退手动模式”**：任何自动控制环都必须在日志与 Prometheus 暴露每一次配额/限速调整的原因与数值，防止“黑盒自调”导致线上排障困难。

3. **坚持先过 Stage 1–3 再开创新线**：在 Batch 1/2 持久化与背压红线未清零前，不提前写任何 Route 1–4 生产代码，避免在不稳的地基上叠复杂算法。