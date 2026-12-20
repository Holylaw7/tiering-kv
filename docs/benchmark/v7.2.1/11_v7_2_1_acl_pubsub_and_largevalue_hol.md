# Tiering-KV v7.2.1 ACL 权限边界、Pub/Sub 协议与大 Value 边界实测报告（实验 15–17）

> **文档编号**：`11-v7.2.1-acl-pubsub-and-largevalue-hol.md`  
> **测试日期**：2026-12-17  
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / `MALLOC_ARENA_MAX=2` + `G1GC`）  
> **测试环境**：4C8G Cloud ECS（ESSD Entry 云盘，无 Swap，`redis-py 8.1.0`）  
> **核心目的**：补齐 `v7.2.1` 单机验证的最后 3 块空白拼图——在线 `ACL` 权限与规则顺序、Pub/Sub 真实客户端兼容性与慢订阅者内存放大、以及大 Value（`1 MiB / 4 MiB`）冷热边界与恢复完整性。

---

## 1. 核心结论一览（1 次运行实锤 2 个真 Bug + 1 个运维边界）

1. **实验 15：黑盒 100% 实锤复现 Batch 2 安全提权漏洞（`B2-P1-5`）**：
   - 执行 `ACL SETUSER testu on >pass123 ~app:* +get +config -@admin` 后，虽然键前缀拦截（`GET other:1` 拒绝）和未授权命令拦截（`PING` 拒绝）生效，但 **`testu` 执行 `CONFIG GET save` 竟然直接被放行并返回 `{'save': '3600 1'}`**！
   - 坐实了 `AclPolicy` 在规则求值时「先 `+cmd` 后 `-@category`」未按顺序撤销已放行命令的安全缺陷，为 Batch 2 提供了最小 4 行复现 POC。
2. **实验 16：新抓出 1 个真实客户端 Pub/Sub 协议 Bug + 印证慢订阅者内存放大（`B2-P1-8`）**：
   - 8 个 `redis-py 8.1.0` 客户端执行 `ps.subscribe("ch:fanout")` 时，全部在解析订阅回包阶段直接抛出 **`IndexError: list index out of range`**（`handle_message` 访问 `response[1]` 越界），说明服务端 `SUBSCRIBE` 回包未按 RESP 规范返回标准 3 元素数组 `["subscribe", "<channel>", <count>]`；
   - 4 个不读 socket 的慢订阅者遭遇 `400 × 32 KB` `PUBLISH`（理论扇出 `~50 MiB`）时，服务端 RSS 直接上涨 **`+39.3 MiB`**（`139.0 → 178.4 MiB`），且慢订阅者断连后 RSS 仍未回落。
3. **实验 17：大 Value 紧热限下的 `maxmemory` 拒写边界与恢复完整性**：
   - 在 `memory.limit = 8 MiB` 极紧热限下连续同步写入 `1 MiB` 大 Key，写满第 8 个后第 9 个触发 **`OutOfMemoryError: command not allowed when used memory > 'maxmemory'`**（大 Value 同步写速率压过后台淘汰腾挪）；
   - 优雅重启后，已成功写入的 **`8 / 8` 个 `1 MiB` 大 Key 100% 字节级 SHA-256 完好恢复**。

---

## 2. 实验 15：在线 ACL 规则顺序实测记录（`B2-P1-5` 实锤 POC）

| 测试命令 | 预期结果 | 实测结果 | 判定 |
| :--- | :--- | :--- | :---: |
| `ACL WHOAMI` / `ACL LIST` | 返回 `default` 及默认规则 | `'default'` / `['user default on nopass ~* &* +@all']` | **PASS** |
| `ACL SETUSER testu on >pass123 ~app:* +get +config -@admin` | 创建受限用户（`-@admin` 撤销 `+config`） | `'OK'` | **PASS** |
| `testu`: `PING` | 拒绝（未授 `+ping`） | `NoPermissionError` | **PASS** |
| `testu`: `GET app:1` | 放行（匹配 `~app:*`） | `None`（放行） | **PASS** |
| `testu`: `GET other:1` | 拒绝（越权键前缀） | `NoPermissionError` | **PASS** |
| **`testu`: `CONFIG GET save`** | **必须拒绝（被后置 `-@admin` 撤销）** | **放行并返回 `{'save': '3600 1'}`** | **FAIL（实锤提权绕过）** |

---

## 3. 实验 16：Pub/Sub 真实客户端兼容与慢订阅者实测

- **16A（`redis-py 8.1.0` 标准订阅扇出）**：
  - 8 线程调用 `ps.subscribe("ch:fanout")` 全部崩溃于 `redis/client.py:1657 ("channel": response[1]) -> IndexError: list index out of range`，接收消息 `[0, 0, 0, 0, 0, 0, 0, 0]`。
  - **修复动作（纳入 Batch 2 协议兼容项）**：检查 `SubscribeCommand` / `PubSub` 编码器，确保 `SUBSCRIBE` / `PSUBSCRIBE` / `UNSUBSCRIBE` 严格返回标准 3 元素 RESP 数组 `["subscribe", <channel>, <Integer count>]`，并补充 `redis-py` 集成测试。
- **16B（慢订阅者大消息扇出）**：
  - 4 个不读 socket 的裸 TCP 订阅者 + `400 × 32 KB` `PUBLISH`：`rss_before = 139.0 MiB` → `rss_peak = 178.4 MiB`（**`+39.3 MiB`**）→ 断连后 `rss_after_close = 178.4 MiB`，印证 `B2-P1-8` 需按字节预算限流订阅者出站队列。

---

## 4. 实验 17：大 Value 边界与恢复完整性

- **17A（`8 MiB` 热限下连写 `1 MiB` / `4 MiB` 大 Key）**：
  - 成功写入 8 个 `1 MiB` Key 后，第 9 个触发 `OutOfMemoryError: command not allowed when used memory > 'maxmemory'`；
  - 重启后校验已写入的 8 个 `1 MiB` Key：**`8/8` 全部字节级完好**（零半写/损坏）。
  - **运维规范建议**：单机生产配置建议保证 `memory.limit >= 32 × max_value_size`，避免大 Value 同步突发写穿后台淘汰速率；长期可在 Stage 6 通过 Blob/KV 分离支持超大 Value 直通落盘。
- **17B（小 Key 并发延迟对照）**：
  - 8 线程纯 `256B` 小 Key 基准：`4,971.8 ops/s`、`P50 = 1.26 ms`、`P99 = 6.25 ms`、`max = 26.09 ms`；
  - 叠加 2 线程高频读冲击（`4,999` 次）：小 Key 维持 `3,986.2 ops/s`、`P50 = 1.58 ms`、`P99 = 6.79 ms`、`max = 169.37 ms`。

---

## 5. 给 Batch 2 的新增实测修复项

除 `00-neon-prompts-archive.md` 既有 Batch 2 清单外，建议顺手合入本次新发现的 1 项协议修复：
- **`[B2-P1-12 实测新增｜报告 11]` 修复 `SUBSCRIBE` 回包格式**：严格按 RESP 规范返回 3 元素数组 `["subscribe", channel, count]`，解决 `redis-py 8.1.0` `IndexError` 崩溃，并通过 8 订阅者 × 200 消息扇出 0 丢失验收。
