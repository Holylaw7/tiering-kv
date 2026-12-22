# Tiering-KV v7.2.1 毛细血管排雷报告：毒药输入 Fuzz、业务框架命令缺口与 Batch 2 漏洞实锤（实验 18–20）

> **文档编号**：`12-v7.2.1-protocol-fuzz-and-framework-compat.md`  
> **测试日期**：2026-12-17  
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS / `MALLOC_ARENA_MAX=2` + `G1GC`）  
> **测试环境**：4C8G Cloud ECS（`redis-py 8.1.0` + 裸 TCP 模糊测试）  
> **核心目的**：针对外围协议解析、业务框架高频选项命令、异常毒药输入与多模型扩展做毛细血管级排雷，为 Batch 2（`v7.2.3`）补齐完整黑盒复现 POC 与生态兼容清单。

---

## 1. 核心结论一览

本次排雷一方面证实了 **畸形 RESP 帧容错与 `WATCH` 乐观锁底盘扎实**，另一方面 **100% 黑盒实锤复现了 3 条 Batch 2 审计漏洞**，并新挖出 **4 个真实业务框架（Spring / Redisson / Celery / Lettuce）一连就会踩坑的高频命令缺口**：

1. **3 条 Batch 2 漏洞 100% 黑盒复现（直接可用作 `Red → Green` POC）**：
   - **`B2-P1-3` `BLPOP` 断连僵尸吞数据**：客户端阻塞在 `BLPOP zq:1 4` 时强断 TCP，随后 `LPUSH zq:1 "MUST_SURVIVE"` 写入的数据直接被僵尸虚拟线程偷吃（`remaining=[]`, `BUG_EATEN=True`）；
   - **`B2-P1-2` `MGET` / `GETDEL` 跨类型泄漏内部编码**：对 Hash 键执行 `MGET` 直接裸吐内部二进制字节 `b'TK\x01\x00\x00\x00\x01\x00\x00\x00\x02f1\x00\x00\x00\nsecret_val'`，且 `GETDEL` 越权删除复合键；
   - **`B2-P1-7` 命令内存无上限放大**：`SETRANGE sr:big 67108864 "X"` 直接分配 `64 MiB` 全零大字符串；`SRANDMEMBER sr:set -10000` 对单元素集合直接循环返回 `10,000` 条。
2. **新挖出 4 个高频业务框架阻断级缺口（强烈建议顺手在 Batch 2 补齐）**：
   - **`SET key val NX PX 5000` 与 `SET key val XX` 报参数错误**（阻断所有基于 `SET NX PX` 的分布式锁如 Redisson / `redis-py lock`）；
   - **`SELECT 0` 报 `unknown command 'select'`**（阻断默认发 `SELECT 0` 握手的连接池如 Spring Data Redis / Celery / Sidekiq；单库引擎应让 `SELECT 0` 返回 `OK`）；
   - **`CLIENT SETNAME` 假成功**：`CLIENT SETNAME app1` 返回 `True`，但紧接着 `CLIENT GETNAME` 返回 `None`；`CLIENT ID` 报 `unknown subcommand 'id'`；
   - **`RENAME`、`INCRBYFLOAT` 缺失**，以及 `TS.ADD` 不支持 `*` 自动时间戳。
3. **正向抗压亮点**：
   - 3 类畸形 RESP 帧（`$-99`、`*99999999`、随机二进制垃圾帧）全部优雅返回 `-ERR Protocol error` / `-ERR unknown command`，进程 100% 存活；
   - **`WATCH` 乐观锁真实生效**（并发修改后 `MULTI/EXEC` 正确抛出 `WatchError` 中止）；
   - `STREAM`（`XADD/XRANGE`）、`JSON.SET/JSON.GET`、`HINCRBY/HSETNX`、`SETBIT/GETBIT/BITCOUNT` 均开箱即用。

---

## 2. 实验 18：毒药输入与畸形 RESP 模糊测试结果

| 测试项 | 输入 / 场景 | 实测结果 | 判定 / 对应 Batch 2 编号 |
| :--- | :--- | :--- | :---: |
| `MGET` / `GETDEL` 跨类型 | 对 Hash 键执行 `MGET` 与 `GETDEL` | 直接返回 `b'TK\x01...secret_val'` 并删除 | **FAIL（实锤 `B2-P1-2`）** |
| `SETRANGE` 超大 offset | `SETRANGE sr:big 67108864 "X"` | 直接返回 `67108865`（64 MiB 分配无拦截） | **FAIL（实锤 `B2-P1-7`）** |
| `SRANDMEMBER` 大负 count | `SRANDMEMBER sr:set -10000` | 返回 `10,000` 条（无上限拦截） | **FAIL（实锤 `B2-P1-7`）** |
| 畸形负长度 Bulk | `*2\r\n$3\r\nGET\r\n$-99\r\n` | `-ERR Protocol error: invalid bulk length`，存活 | **PASS** |
| 畸形超大数组声明 | `*99999999\r\n$4\r\nPING\r\n` | `-ERR Protocol error: invalid multibulk length`，存活 | **PASS** |
| 随机二进制垃圾帧 | `\xff\xfe\x00\x01garbage_frame\r\n` | `-ERR unknown command`，存活 | **PASS** |
| 伪造 `TK` 头探测 | `SET` 写入 `TK`+type+`0x7fffffff` | 进程存活，`LRANGE` 报 `WRONGTYPE`（`0x01` 实为 Hash，仍需按 `B2-P1-1` 对各 Codec 补齐剩余字节校验） | **需源码级加固 `B2-P1-1`** |

---

## 3. 实验 19 & 20：业务框架高频命令与多模型探针矩阵

| 类别 | 命令 / 场景 | 实测结果 | 评估 |
| :--- | :--- | :--- | :---: |
| 连接池握手 | `SELECT 0` / `SELECT 1` | `unknown command 'select'` | **GAP（`SELECT 0` 必补）** |
| 连接元信息 | `CLIENT SETNAME app1` + `GETNAME` | `SETNAME -> True`，但 `GETNAME -> None` | **BUG（未持久化到连接态）** |
| 连接元信息 | `CLIENT ID` | `unknown subcommand 'id'` | **GAP** |
| **分布式锁核心** | **`SET lk:1 t1 NX PX 5000` / `SET XX`** | **`wrong number of arguments for 'set'`** | **P1 高危缺口（必补）** |
| 过期与键管理 | `PERSIST + PTTL` | `(False, -2)` | **PASS** |
| 键重命名 | `RENAME rn:a rn:b` | `unknown command 'rename'` | **GAP** |
| 浮点自增 | `INCRBYFLOAT flt:1 2.25` | `unknown command 'incrbyfloat'` | **GAP** |
| 哈希与位图 | `HINCRBY` / `HSETNX` / `SETBIT/GETBIT/BITCOUNT` | 全部返回正确 | **PASS** |
| 事务乐观锁 | `WATCH` 冲突检测 | `PROPERLY_ABORTED`（正确中止） | **PASS** |
| **阻塞队列** | **`BLPOP` 断连后 `LPUSH`** | **`remaining=[] (BUG_EATEN=True)`** | **FAIL（实锤 `B2-P1-3`）** |
| 多模型扩展 | `XADD/XRANGE`、`JSON.SET/JSON.GET` | 全部返回正确 | **PASS** |
| 多模型扩展 | `TS.ADD ts:1 * 12.5` | `invalid TS.ADD arguments`（不支持 `*`） | **GAP** |

---

## 4. 给 Batch 2（`v7.2.3`）的生态兼容补齐优先级建议

结合报告 `04`、`11`、`12` 的全部黑盒实测，建议在 Batch 2 安全加固时，顺手把以下 **6 项低成本、高回报的真实客户端阻断问题** 一次性清零（每项改动量极小，但能大幅提升开源生态开箱体验）：

1. **`SET` 补齐 `NX / XX / EX / PX / KEEPTTL` 组合选项**（解锁全部 Redis 分布式锁生态）；
2. **`SELECT 0` 返回 `OK`**（`db != 0` 返回 `ERR DB index is out of range`，解锁主流连接池默认握手）；
3. **修复 `HELLO 3` `proto` 为 Integer `:3\r\n` + 同步版本号**（解锁 `redis-py 8.x` / Lettuce 6+ RESP3）；
4. **修复 `SUBSCRIBE` 回包为标准 3 元素 RESP 数组**（解锁 `redis-py` Pub/Sub）；
5. **修复 `CLIENT SETNAME` 状态保存并补 `CLIENT LIST` / `CLIENT ID`、`CONFIG GET appendonly`、`UNLINK`**；
6. **在 Batch 2 安全红线内彻底关闭 4 个已实锤 POC**：慢消费者背压（`04`）、`ACL +cmd -@category` 绕过（`11`）、`BLPOP` 断连吞数据（`12`）、`MGET/GETDEL` 裸吐 `TK` 字节与 `SETRANGE/SRANDMEMBER` 无上限放大（`12`）。
