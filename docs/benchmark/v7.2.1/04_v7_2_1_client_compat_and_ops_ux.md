# Tiering-KV v7.2.1 真实客户端生态兼容性、协议诊断与慢消费者背压基线报告（实验 2）

> **文档编号**：`04-v7.2.1-client-compat-and-ops-ux.md`
>
> **测试日期**：2026-12-17
>
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / ZGC / `io_transport=epoll` / `-Xms256m -Xmx512m`）
>
> **测试环境**：4C8G Cloud ECS（Linux x86_64，无 Swap，`redis-cli 6.0.16`、`redis-benchmark 6.0.16`、`redis-py 8.1.0`）
>
> **核心目的**：跳出自研 `SoakDriver`，使用真实第三方 Redis 客户端工具链检验协议兼容性、吞吐表现、慢消费者反 OOM 能力与运维可观测性，为 Batch 2（`v7.2.3`）与 Stage 3（`v7.3.0`）提供改造前红线证据（Red Baseline）。

## 1. 核心结论一览

本次实验在真实第三方工具链下同时验证了 **性能底盘、协议兼容缺口、大单 Key 复杂度退化、慢消费者内存失控** 四个维度，抓出了 4 个如果不跑真实客户端极易遗漏的生产级问题：

1. **第三方标准压测性能强劲**：`redis-benchmark`（50 并发、256B value）下，无 Pipeline `GET` 达 **59.9K ops/s**、`ZADD` 达 **65.6K ops/s**、`PING_BULK` 达 **72.8K ops/s**；开启 **`P=16` Pipeline** 后，**`GET` 飙升至 686.5K ops/s（68.6 万 QPS）**、**`SET` 达 175.3K ops/s（17.5 万 QPS）**。

2. **定位到 `RESP3` 握手 1 处低级但致命的协议 Bug**：`redis-py 8.1.0`（`protocol=3`）连接直接抛出 `ConnectionError: Invalid RESP version`。抓包证实 `HELLO 3` 回包将 `proto` 字段编成了 Bulk String（`$1\r\n3\r\n`）而非 RESP Integer（`:3\r\n`），同时 `version` 字段仍残留硬编码旧版本号 `3.4.0`。

3. **实锤单 Key List 的** $O(N^2)$ **写放大退化**：`redis-benchmark -t lpush/rpush/lpop/rpop`（50 并发向同一 key 灌 30,000 个元素）全部在 12s 内超时；单线程梯度实测证实 `n=100 → 2000` 时平均单次耗时从 **`0.912 ms/op` 恶化至 `4.987 ms/op`**（总耗时增长 **109 倍**），与整对象序列化/反序列化 + 全量 WAL 写入模型完全吻合。

4. **实锤慢消费者可 2 秒打爆 1C1G 容器（Batch 2 P0 红线证据）**：在 `-Xmx512m` 实例上，仅 16 个不读取响应的慢客户端请求 `64 KB` key，**2 秒内 RSS 从 `616 MiB` 暴涨至 `1,164 MiB`，3 秒冲至 `1,369 MiB`（`+753 MiB`，达 `-Xmx` 的 2.67×）**，客户端全断后 RSS 仍滞留 **`1,170 MiB`**，且 `server.log` 全程无任何背压告警或主动断连日志。

## 2. 实验 2A：第三方 `redis-benchmark` 基准与 `redis-py 8.1.0` 兼容矩阵

### 2.1 `redis-benchmark 6.0.16` 吞吐表现（50 并发，256B Value）

| 模式 | 命令 | 吞吐（ops/s） | 备注 / 诊断 | 
| ----- | ----- | ----- | ----- | 
| `P=1`（`n=30,000`） | `PING_BULK` | **72,815.53** | RESP 数组协议 | 
| `P=1`（`n=30,000`） | `PING_INLINE` | **50,335.57** | 纯文本内联协议支持正常 | 
| `P=1`（`n=30,000`） | `ZADD` | **65,645.52** | 有序集合 | 
| `P=1`（`n=30,000`） | `GET` | **59,880.24** | 热内存读路径 | 
| `P=1`（`n=30,000`） | `HSET` | **44,776.12** | 哈希写入 | 
| `P=1`（`n=30,000`） | `SADD` | **43,227.66** | 集合写入 | 
| `P=1`（`n=30,000`） | `INCR` | **31,847.13** | 原子自增 + WAL | 
| `P=1`（`n=30,000`） | `SET` | **26,761.82** | 写路径走 4-shard WAL（`EVERY_SEC`） | 
| `P=1`（`n=30,000`） | `LPUSH` / `RPUSH` / `LPOP` / `RPOP` | **TIMEOUT (>12s)** | 单 key 3 万元素触发 $O(N^2)$ 退化（见第 3 节） | 
| `P=16`（`n=100,000`） | **`GET`** | **686,465.75** | Pipeline 读吞吐放大 **11.5×** | 
| `P=16`（`n=100,000`） | **`SET`** | **175,328.66** | Pipeline 写吞吐放大 **6.55×** | 

### 2.2 `redis-py 8.1.0` 全功能兼容性矩阵（27 项实测）

| 类别 | 测试项 | 结果 | 实测现象 / 原始回包 | 
| ----- | ----- | ----- | ----- | 
| 基础协议 | 裸 TCP `PING\r\n`（Inline） | **PASS** | `b'+PONG\r\n'` | 
| 基础协议 | RESP2 `PING` / `ECHO` | **PASS** | `True` / `'hello'` | 
| 基础协议 | **RESP3 `HELLO 3` + `HGETALL`** | **FAIL** | `ConnectionError: Invalid RESP version`（见 3.1） | 
| String | `SET/GET`, `MSET/MGET`, `INCR/DECR`, `SETEX/TTL`, `APPEND/STRLEN` | **PASS** | 语义与返回值完全兼容 | 
| String | **`UNLINK`** | **FAIL** | `ResponseError: unknown command 'unlink'` | 
| Hash | `HSET/HGET/HGETALL/HLEN/HDEL` | **PASS** | 全部通过 | 
| List | `LPUSH/RPUSH/LRANGE/LLEN/LPOP/RPOP`（小集合） | **PASS** | 功能正确，但大单 key 存在 $O(N^2)$ 退化 | 
| Set | `SADD/SMEMBERS/SISMEMBER/SCARD/SREM` | **PASS** | 全部通过 | 
| ZSet | `ZADD/ZRANGE/ZSCORE/ZCARD/ZRANGEBYSCORE/ZREM` | **PASS** | 全部通过 | 
| Pipeline & 事务 | 非事务 Pipeline / `MULTI/EXEC` 事务 | **PASS** | `[True, '1']` / `[True, 11, 'ok']` | 
| 大 Value 边界 | `64 KB` / `1 MB` / `4 MB` String `SET/GET` | **PASS** | 读写长度 100% 匹配 | 
| 脚本 | `EVAL`（Lua） | **EXPECTED FAIL** | 优雅报错：`scripting engine not available in this build (no Lua runtime)` | 
| 运维与元数据 | `SCAN`, `DBSIZE`, `INFO`, `CONFIG GET save` | **PASS** | `INFO` 返回完整字段含 `tieringkv_version` | 
| 运维与元数据 | `COMMAND COUNT` | **PASS（协议正确）** | 原始回包 `:164\r\n`（共实现 164 条命令；仅 `redis-py` 通用解析器映射差异） | 
| 运维与元数据 | **`CONFIG GET appendonly`** | **GAP** | 返回空数组 `*0\r\n`，导致 `redis-benchmark` 报 `failed to fetch CONFIG` | 
| 运维与元数据 | **`CLIENT LIST`** | **FAIL** | `ResponseError: unknown subcommand 'list'` | 
| 运维与元数据 | **`MEMORY USAGE`** | **FAIL** | `ResponseError: unknown command 'memory'` | 

## 3. 协议抓包与根因诊断

### 3.1 `HELLO 3` 原始字节抓包（RESP3 握手失败根因）

发送 `*2\r\n$5\r\nHELLO\r\n$1\r\n3\r\n`，服务端原始返回：

```
b'%4\r\n$6\r\nserver\r\n$10\r\ntiering-kv\r\n$7\r\nversion\r\n$5\r\n3.4.0\r\n$5\r\nproto\r\n$1\r\n3\r\n$4\r\nmode\r\n$10\r\nstandalone\r\n'

```

**两处明确缺陷**：

1. **类型违规（P1 阻断现代客户端）**：Redis RESP3 规范要求 `proto` 的值必须为 **Integer `:3\r\n`**，而当前编码成了 Bulk String **`$1\r\n3\r\n`**。`redis-py 8.1.0`（以及 Lettuce 6+、go-redis v9 等严格类型校验客户端）校验 `proto == 3` 失败，直接断开连接。

2. **版本号陈旧**：`version` 字段仍硬编码为 **`3.4.0`**，未同步读取项目当前版本 `7.2.1`；同时建议补齐标准字段 `id`（连接 ID，Integer）与 `role`（`"master"`）。

### 3.2 `CONFIG GET` 原始字节抓包

* `CONFIG GET save` → `*2\r\n$4\r\nsave\r\n$6\r\n3600 1\r\n`

* `CONFIG GET appendonly` → `*0\r\n`

**根因**：`redis-benchmark 6.0.16` 启动时同时探测 `save` 与 `appendonly`，收到空数组后打印 `ERROR: failed to fetch CONFIG`。由于 Tiering-KV 默认启用 4-shard WAL，建议 `CONFIG GET appendonly` 返回 `["appendonly", "yes"]`（并在未启用 WAL 时返回 `"no"`）。

### 3.3 单 Key `LPUSH` $O(N^2)$ 写放大梯度实测

向同一个 key `bench:list` 连续 `LPUSH` 256B 元素（单线程顺序执行）：

| 目标元素数 `n` | 总耗时（ms） | 平均单次耗时（ms/op） | 相对 `n=100` 放大倍数 | 
| ----- | ----- | ----- | ----- | 
| 100 | 91.2 | **0.912** | 1.00× | 
| 500 | 798.2 | **1.596** | 1.75×（总耗时 8.8×） | 
| 1,000 | 2,208.7 | **2.209** | 2.42×（总耗时 24.2×） | 
| 2,000 | 9,974.9 | **4.987** | **5.47×（总耗时 109.4×）** | 

**工程解释**：元素数量增长 20 倍时，总耗时暴涨 109 倍，单次写入耗时呈线性攀升。这证明当前 List（以及同构的整对象编码集合）在每次修改时执行了全量对象重序列化与大条 WAL 写入。在完成增量/分片编码演进前，必须在 Batch 2 增加**单集合元素/字节上限保护（防 codec OOM）**，并在 README 明确标注「大单集合（>1K 元素）不适合高频单元素写」。

## 4. 实验 2B：慢消费者背压 / Anti-OOM 红线复现（Batch 2 P0 证据）

### 4.1 复现方法

* 服务端：`-Xms256m -Xmx512m`（与 `1C1G` 容器配置一致），预写入 1 个 `64 KB` key（`k:big64k`）。

* 慢客户端：16 个非阻塞 TCP 连接，每 200ms 批量连续发送 `500 × GET k:big64k`（单批理论响应 `32 MiB`），**全程不调用 `recv()` 读取任何响应**，持续 10 秒后关闭连接。

### 4.2 服务端 RSS 与连接数每秒变化

| 时间 | 进程存活 | `VmRSS` | 活跃连接数（`/metrics`） | 关键观察 | 
| ----- | ----- | ----- | ----- | ----- | 
| `t=1s` | 1 | `616 MiB` | `0` | 压测前稳态基线 | 
| **`t=2s`** | 1 | **`1,164 MiB`** | `10` | **1 秒内暴涨 +548 MiB**，已突破 `1 GiB` 容器红线 | 
| **`t=3s`** | 1 | **`1,369 MiB`** | `7` | **峰值暴涨 +753 MiB（达 `-Xmx512m` 的 2.67×）** | 
| `t=4s..12s` | 1 | `1,170 MiB` | `1` | 持续卡在 `1,170 MiB`，客户端共发出 119 批 | 
| `t=13s..14s` | 1 | **`1,170 MiB`** | `0` | 所有慢客户端关闭后，RSS 仍未归还 OS；`server.log` **0 条告警** | 

### 4.3 结论与 Stage 2（Batch 2）验收标准

* **问题确认**：在 `v7.2.1` 中，服务端写路径缺少基于 Netty `Channel.isWritable()` 与 `WRITE_BUFFER_WATER_MARK` 的读暂停（`AUTO_READ=false`）及超限慢连接熔断机制，导致未刷出的出站响应在 Netty 堆外/堆内发送队列中瞬间堆积，**2 秒即可在 `1C1G` 环境下触发内核 OOMKill**。

* **Stage 2（`v7.2.3`）验收红线（Green Baseline）**：重跑完全相同的 16 连接慢消费者脚本，服务端必须满足：

  1. 峰值 RSS 增幅 `< 128 MiB`（绝对不突破 `-Xmx + 256 MiB`）；

  2. 触发高水位后自动暂停读取（`AUTO_READ=false`）或按 `client-output-buffer-limit` 主动断开恶意慢连接，并在 `server.log` 记录清晰告警与 Prometheus 计数。

## 5. 实验 2C：管理端口与运维可观测性体检

* **启动日志自述清晰**：`Tiering-KV management HTTP listening on 19100 (/healthz, /readyz, /metrics)` 与 `Tiering-KV listening on 16379 (io_transport=epoll, requested=auto)` 一目了然，排障体验良好。

* **K8s 探针开箱可用**：`GET /healthz` → `HTTP 200 ok`、`GET /readyz` → `HTTP 200 ready`。

* **Prometheus `/metrics` 指标完备**：`HTTP 200 (8,209B)`，原生覆盖连接数、QPS、P50/P95/P99/Max 延迟、热内存字节与 key 数、冷 SSTable 数量与磁盘占用、Flush/Migration/Compaction 计数及 `tieringkv_compaction_throttled_ms_total` 限速阻塞耗时，可直接接入 Grafana 看板。

## 6. 给 Neon 的优先级行动清单（按发布节奏对齐）

| 优先级 | 归属阶段 | 具体改造项 | 预估改动量 | 验收方式 | 
| ----- | ----- | ----- | ----- | ----- | 
| **P0** | Stage 2（Batch 2） | Netty `WRITE_BUFFER_WATER_MARK` + `channelWritabilityChanged` 暂停 `AUTO_READ` + 超限慢客户端自动断连与指标打点 | 中 | 重跑实验 2B，RSS 增量 `< 128 MiB` | 
| **P0** | Stage 2（Batch 2） | Typed Codec / 大集合单 Key 体积与元素上限保护（防 $O(N^2)$ 拖死与 OOM） | 中 | 超限返回明确错误，不拖死其他请求 | 
| **P1** | Stage 1/2 顺手修 | 修复 `HELLO 3` 回包：`proto` 改为 Integer `:3\r\n`，`version` 改为动态构建版本，补 `id`/`role` | 极小（<20 行） | `redis-py 8.1.0` `protocol=3` 全通过 | 
| **P1** | Stage 2 顺手修 | 补齐 `UNLINK`（复用异步/同步 DEL）、`CLIENT LIST`、`CONFIG GET appendonly` | 小 | `redis-benchmark` 零 `CONFIG` 报错；`redis-py` 矩阵通过 | 
| **P2** | 文档（README） | 在兼容性表诚实标注：暂不含 Lua `EVAL`、`MEMORY USAGE`，并说明大单 List/集合写放大边界 | 文档 | 对齐 `00d` 开源 README 模板 | 
