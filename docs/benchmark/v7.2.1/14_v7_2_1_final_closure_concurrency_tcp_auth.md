# Tiering-KV v7.2.1 封箱收官实测报告：跨分片事务死锁、优雅停机、TCP 极限拆包与全局鉴权（Exp 25–28）

> **测试目的**：对单机 `v7.2.1` 做最后一次全维度盲区排雷，覆盖 Exp 19 遗留的 `PERSIST/PTTL` 疑点、跨分片反序 `MULTI/EXEC` 死锁风险、Lua `EVAL` 运行时状态、`BGSAVE` 真快照落盘、`SIGTERM` 并发写优雅停机（K8s 滚动发布场景）、TCP 1-byte 拆包/粘包/半开 `RST` 资源回收、全局 `server.password` 鉴权门禁以及并发写入下的 `SCAN`/`HSCAN`/`ZSCAN` 游标收敛。
> **测试环境**：4C8G ESSD 云主机，`tiering-server-7.2.1-shaded.jar`，JVM `-Xms256m -Xmx512m -XX:+UseG1GC`，`MALLOC_ARENA_MAX=2`，客户端 `redis-py 8.1.0`（`protocol=2`）。

## 一、核心结论一览

| 实验编号 | 测试维度 | 结果 | 关键实测数据 / 发现 |
| :--- | :--- | :--- | :--- |
| **Exp 25a/b** | `EXPIRE`/`PERSIST`/`EXPIREAT`/`PEXPIREAT`/`PEXPIRE`（热层 + 重启） | **PASS** | 洗清 Exp 19 疑点；热层与重启后 TTL/PERSIST 均毫秒级精确保留 |
| **Exp 25c** | 8 线程跨 Shard 反序 `MULTI/EXEC` 死锁与守恒 | **PASS** | `800/800` 成功，`0` 错误，`0` 挂起，耗时 `0.33s`，总额 `16000/16000` |
| **Exp 25d** | Lua 脚本生态探针（`EVAL` / `SCRIPT LOAD`） | **能力边界** | `EVAL` 明确返回 `scripting engine not available in this build (no Lua runtime)`；`SCRIPT LOAD` 返回 SHA1 |
| **Exp 25e** | 多键原子操作（`MSETNX` / `EXISTS` / `DEL`） | **PASS** | `MSETNX` 冲突时整批回滚（`mk:3=None`），`EXISTS=2`，`DEL=2` |
| **Exp 26a** | 并发 `BGSAVE` 互斥与快照文件落盘 | **PASS** | 并发第 2 个正确拒绝 `Background save already in progress`；磁盘落盘 `checkpoint.bin` + `snapshot-manifest.json` + `LATEST` |
| **Exp 26b** | 4 线程持续写入下 `SIGTERM` 优雅停机 + 重启校验 | **PASS** | `100.2 ms` 优雅退出；`6,231/6,231` 已确认写 `0` 丢失、`0` 损坏；String/Hash/ZSet/TTL `100%` 恢复 |
| **Exp 27a/b/c** | TCP 1-byte 极限拆包、50 命令粘包、64 KiB 超长 Key | **PASS** | 1-byte 逐字节发送正常返回 `+OK` 与值；50 粘包 `50/50`；64 KiB Key 读写正常 |
| **Exp 27d** | 50 个半开 Slowloris 连接（25 正常断 + 25 `TCP RST`） | **PASS** | 攻击期间 `PING 1.66ms`；`connected_clients` `1 → 51 → 1` 零槽位泄漏 |
| **Exp 28a** | `server.password` 全局鉴权门禁 | **PASS** | 未鉴权 `GET/SET/INFO/CONFIG/FLUSHALL` 全部拦截；错误密码拒绝；正确密码放行 |
| **Exp 28b** | 并发读写下的 `SCAN` / `HSCAN` / `ZSCAN` | **部分缺口** | `SCAN`、`HSCAN` 在并发变更下正常收敛至游标 `0`；`ZSCAN` 返回 `unknown command 'zscan'` |

## 二、逐项详细实测数据

### Exp 25：`PERSIST/PTTL`、跨 Shard 反序事务死锁与 Lua 探针

1. **TTL 家族与重启持久性（25a/25b）**
   - 热层实测：`EXPIRE=True (ttl=59, pttl=59995)` → `PERSIST=True (ttl=-1, pttl=-1, val='v1')`；`EXPIREAT=True (ttl=119)`；`PEXPIREAT=True (pttl=119231)`；`PEXPIRE=True (pttl=59999)`。
   - 优雅重启（`stop_ms=205`）后复查：`k_ttl1=('v1', ttl=-1)`、`k_ttl2=('v2', ttl=117)`、`k_ttl3=('v3', pttl=117523)`、`k_ttl4=('v4', pttl=58293)`，过期时间与持久标记完整保留。
2. **跨 Shard 反序 `MULTI/EXEC` 死锁压测（25c）**
   - 16 个账户键（初值各 `1000`，总额 `16000`）分布在多个 Shard，8 线程按相反键序（偶数线程 `tx:a→tx:b`，奇数线程 `tx:b→tx:a`）并发执行 800 次 `MULTI / DECRBY / INCRBY / EXEC`。
   - 结果：`ok=800/800, err=0, hung_threads=0, elapsed=0.33s, sum=16000 (PASS=True)`，无死锁且严格守恒。
3. **Lua 运行时与多键原子语义（25d/25e）**
   - `EVAL` 返回 `ResponseError: scripting engine not available in this build (no Lua runtime)`；`SCRIPT LOAD "return 1"` 返回 SHA1 `'e0e1f9fabfc9d4800c877a703b823ac0578ff8db'`。文档与选型说明中需明确声明“当前发行版未内置 Lua 引擎”，避免依赖 Redisson/Lua 限流的业务误判。
   - `MSETNX` 全新键返回 `True`，部分键冲突返回 `False` 且未污染新键（`mk:3=None`）；`EXISTS` 返回 `2`，`DEL` 返回 `2`。

### Exp 26：`BGSAVE` 快照落盘与 `SIGTERM` 并发写优雅停机

1. **并发 `BGSAVE` 与快照结构（26a）**
   - 写入 200 String + 20 Hash + 20 ZSet + 20 TTL Key 后，双线程并发调用 `BGSAVE`：返回 `[('OK', True), ('ERR', 'ResponseError: Background save already in progress')]`，互斥保护生效，`LASTSAVE` 更新至 `2026-12-17 18:59:44`。
   - 数据目录生成完整快照产物：`snapshots/LATEST`（26 B）、`snapshots/snap-*/checkpoint.bin`（15,461 B）、`META`（30 B）与 `snapshot-manifest.json`（1,554 B）。
2. **`SIGTERM` 并发写零丢数（26b）**
   - 4 个写入线程持续执行 `SET` 1.5s 后向主进程发送 `SIGTERM`：服务端在 **`100.2 ms`** 内完成优雅退出（远低于 K8s 默认 30s 终止宽限期），期间共确认 `6,231` 次写入。
   - 重启后全量回查：`sigterm_acked=6231, lost=0, corrupt=0`；`bg_restore: s=200/200, h=20/20, z=20/20, ttl=20/20`。

### Exp 27：TCP 字节流边界与半开连接抗压

- **1-byte 极限拆包（27a）**：逐字节发送 `SET` 与 `GET`（每字节间隔 1ms），服务端完整重组 RESP 帧并返回 `+OK\r\n` 与 `$10\r\nfrag_value\r\n`（`PASS=True`）。
- **50 命令单包粘包（27b）**：单次 `sendall` 拼接 50 条 `SET`，完整收回 `50/50` 个 `+OK\r\n`，`coal:49='val:49'`。
- **64 KiB 超长 Key（27c）**：`65,536` 字节 Key 正常写入与读回（`got='ok64k'`）。
- **50 半开连接 + `TCP RST`（27d）**：50 条连接各发送半截 RESP 帧 `*3\r\n$3\r\nSET\r\n$5\r\nhalf_` 后挂起，期间正常客户端 `PING` 耗时仅 **`1.66 ms`**；随后 25 条正常关闭、25 条 `SO_LINGER(1,0)` 强发 `RST`，1s 后 `connected_clients` 从 `51` 精准回落至 `1`，无文件描述符或连接槽位泄漏。

### Exp 28：全局鉴权门禁与并发游标迭代

- **全局鉴权（28a）**：通过 YAML 配置 `server.password` 启动后日志确认 `server.auth=enabled`。未鉴权连接执行 `GET`、`SET`、`INFO`、`CONFIG GET save`、`FLUSHALL` 全部被拦并抛出 `AuthenticationError: Authentication required.`；错误密码 `AUTH wrongpass` 同样被拒绝；正确密码 `AUTH` 后 `SET/GET` 正常放行。
- **并发游标迭代（28b）**：3,000 Key + 500 字段 Hash + 500 成员 ZSet 在 2 线程持续写删下迭代：`SCAN` 与 `HSCAN` 均正常收敛并退出循环；调用 `ZSCAN` 时触发 `ResponseError: unknown command 'zscan'`，确认为 `v7.2.1` 未实现的集合迭代命令（建议与 `SSCAN` 一并纳入 Batch 2/生态兼容补齐清单）。

## 三、冻结期 28 组实验封箱结论

至此，`v7.2.1` 单机存储引擎已完成 28 组覆盖存储内核、并发事务、磁盘损坏、内存/JVM 画像、竞品对标、协议安全与网络字节流的全栈实测（报告 `01`–`14`）。底层持久化、并发守恒、优雅停机、TCP 解码与基础鉴权均达到生产可用基线；所有已实锤的待修缺陷（`HELLO 3`、`SUBSCRIBE`、`ACL` 规则顺序、`BLPOP` 断连、`MGET/GETDEL` 类型绕过、`SETRANGE/SRANDMEMBER` 边界、慢消费者背压、`SET NX PX/XX`、`SELECT 0`、`CLIENT SETNAME`、`ZSCAN`、90% 删除墓碑压缩触发与冷层 `pread + BlockCache`）边界完全清晰，可直接进入周一 `v7.2.2 → v7.2.3 → v7.3.0` 研发执行阶段。
