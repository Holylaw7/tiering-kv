# ADR-0404: 服务端抗 OOM 背压、协议/框架兼容修复、安全鉴权与命令边界（v7.2.3 / Batch 2）

- **状态**：Accepted（Tech Lead 拍板 `GO: 1 / 1 / 1 / 1` + 3 条实现 Redline）
- **目标版本**：`v7.2.3`（Stage 2 · Batch 2）
- **基线分支**：`develop @ c04a848f`（`v7.2.2` Batch 1 + `fix(docker)` 锁定 `eclipse-temurin:25-jre-noble`，`container-image-scan` 4/4 全绿，`.trivyignore = 0`）
- **实施分支**：`fix/v7.2.3-batch2-backpressure-protocol-security`

---

## 1. Context & Verified Baseline（逐条源码实勘、去伪存真与根因归并）

`v7.2.1` 冻结期 28 组云端全栈验证（报告 `04`、`05`、`07`、`11`、`12`、`14`）在真实第三方客户端（`redis-py 8.1.0`、`redis-benchmark 6.0.16`、`redis-cli 6.0.16`）与裸 TCP 模糊/慢消费攻击下，实锤暴露了慢消费者 3 秒打爆 `1C1G` 容器（RSS `+753 MiB`）、`HELLO 3` / `SUBSCRIBE` 协议格式不兼容、`ACL` 规则顺序绕过、`BLPOP` 断连吞元素、`MGET`/`GETDEL` 泄漏内部 `TK` 二进制编码、`SETRANGE`/`SRANDMEMBER` 无上限放大、`SET NX PX` / `SELECT 0` / `CLIENT` / `CONFIG GET appendonly` / `UNLINK` / `RENAME` / `INCRBYFLOAT` / `ZSCAN` / `SSCAN` 生态缺口，以及 `ENOSPC` 缺服务端日志与指标。

本次对 `develop @ 46937e0d` 源码执行**只读逐行核验**（覆盖 `B2-P0-1 ~ B2-P0-2`、`B2-P1-1 ~ B2-P1-11`、`B2-P1-12` 及 3 项新增复核 + `container-image-scan`），结论：**全部 16 项均获源码精确定位（0 误报），并额外顺藤摸瓜发现 6 处关联隐性缺陷与 5 处既有单测契约约束**，最终收敛为 **4 个高内聚根因主题**。

### 1.1 逐条源码核验表

| 编号 | 级别 | 结论 | 精确源码位置 | 实锤根因、触发路径与关联发现 |
| :--- | :---: | :---: | :--- | :--- |
| **`B2-P0-1`** | P0 | **实锤** | `RespDecoder.java:25-27,101-119,134,148,203-225,272-306` | `MAX_BULK_LENGTH = 512 MiB`、`MAX_ARRAY_LENGTH = 1,048,576` 且**无入站查询缓冲总字节上限**（`client-query-buffer-limit`）；单条大数组可在半包重解析路径上反复分配 `ArrayList` + `byte[]`（$O(N^2)$ GC/CPU 放大）；`decode()` 循环一次排空整个入站 `ByteBuf` 至 `out` 列表，导致后续 `setAutoRead(false)` 无法中途截断单包数千条流水线。 |
| **`B2-P0-2`** | P0 | **实锤** | `TieringKvServer.java:38-39,99`<br>`CommandHandler.java:147-149,235-238,327-368,468-515,556-569`<br>`ResponseBatcher.java:37-62`<br>`ResponseBuffer.java:29-58` | `TieringKvServer` 虽设 `WriteBufferWaterMark(64 KiB, 512 KiB)`，但 `CommandHandler` **从未覆写 `channelWritabilityChanged`**、**从未检查 `ctx.channel().isWritable()`**；`maybePauseAutoRead` 仅看命令条数 `inflight+deferred >= 4096`；更致命的是**内联 `GET`（L235-238）不增 `inflight` 且直接早退**，而 `ResponseBatcher` 仅按条数 `64` 刷盘（`64 × 64 KB = 4 MiB` 单块），异步/内联响应源源不断灌入 Netty 无界 `ChannelOutboundBuffer`，导致 16 慢消费者 3s RSS 暴涨 `+753 MiB` 且 0 告警日志。 |
| **`B2-P1-1`** | P1 | **实锤** | `HashCodec.java:24-50`<br>`ListCodec.java:22-45`<br>`SetCodec.java:24-38`<br>`ZSetCodec.java:34-54`<br>`StreamCodec.java:77-172`<br>`MultiModelCodec.java:69-135` | 除 `MultiModelCodec` 已校验长度外，**全部 5 个基础复合 Codec（Hash/List/Set/ZSet/Stream）均无 `payload.length` 剩余字节校验与负长度校验**，直接用解码出的 `count` / `length` 调用 `new ArrayList<>(count)` / `new LinkedHashMap<>(count)` / `new byte[length]`，畸形/损坏载荷可瞬时触发 OOM 或 `NegativeArraySizeException` / `ArrayIndexOutOfBoundsException`；且单键集合无元素数/总字节保护，易触发报告 04 实测的单 List $O(N^2)$ 写放大拖死。 |
| **`B2-P1-2`** | P1 | **实锤** | `MgetCommand.java:29-33`<br>`GetDelCommand.java:27-35`<br>`GetSetCommand.java:28-41`<br>`ListCommand.java:197-209` | `MgetCommand` 未判 `TypedValueCodec.typeOf(v) != ValueType.STRING`，直接裸吐 Hash/List 内部 `TK\x01...` 二进制；`GetDelCommand` 未判类型且直接执行 `atomic.getDelete()`，**越权破坏删除非 String 复合键并泄漏编码**。**关联发现**：`ListCommand.rpoplpush()`（L197-209）漏捕获 `TypeSupport.WrongTypeException`，对非 List 键触发 `ERR internal error` 并断连；`GetSetCommand` 存在 `get()` 与 `atomic.getSet()` 间的 TOCTOU 类型窗口。 |
| **`B2-P1-3`** | P1 | **实锤** | `CommandEngine.java:1114-1225`<br>`ConnectionContext.java:149-156`<br>`BlockingListNotifier.java:49-95`<br>`ListCommand.java:229-272` | `ConnectionContext` 无关闭标志与活跃阻塞等待取消注册，`cleanup()` 不中断 `awaitAndPopAsync` 虚拟线程；僵尸虚拟线程在客户端 `RST`/`FIN` 后继续轮询并提交 `tryBlockingPopNow` 偷吃 `LPUSH` 元素，最终被 `CommandHandler.complete():474` 静默丢弃（且 `timeout=0` 时永久泄漏虚拟线程）。**关联发现**：`ListCommand.push()`（L247-272）与 `pushSingle()`（L229-241）均**未调用 `BlockingListNotifier.notifyPush(key)`**（仅 `linsert` L158 调用了），导致 `BLPOP` 每次推送被迫白等最多 50ms 轮询周期。 |
| **`B2-P1-4`** | P1 | **实锤** | `AclPolicy.java:53-84,424-521` | `extractKeys()` 漏抽多键命令：`watch`（仅查 `args[0]`）、新接入的 `rename`（双键，默认漏查目标键 `args[1]`）、`xread`/`xreadgroup`（返回空列表跳过键检查）；`globMatches()`（L495-498）经 `UTF_8` 转 `String` 对非法字节做 `\uFFFD` 替换，非二进制安全；`READONLY_COMMANDS`/`KEYLESS_COMMANDS`/`string`/`set` 需补齐 `select`/`sscan`/`zscan`/`incrbyfloat`。 |
| **`B2-P1-5`** | P1 | **实锤** | `AclPolicy.java:391-420,576-601` | `MutableRule` 使用 4 个无序集合，`-@admin` 不清除已放入 `allowedCommands` 的 `config`，且 `allowsCommand()`（L580-582）在校验 `deniedCategories`（L595）**之前**直接放行 `allowedCommands`，导致 `ACL SETUSER u on >p ~app:* +get +config -@admin` 允许 `CONFIG GET save` 提权绕过。 |
| **`B2-P1-6`** | P1 | **实锤** | `ScanCommand.java:25-30,47-99,126-162`<br>`HashCommand.java:59-113`<br>`SetFamilyCommand.java:43-61`<br>`ZSetCommand.java:39-55` | `ScanCommand` 静态 `STATES` 最多缓存 1024 份**全库键快照 `List<byte[]>`**（50 万键 × 100 游标 = `~2 GiB` 堆 OOM）；`compileGlob()` 用 `java.util.regex.Pattern` 存在 **ReDoS**；`COUNT` 无上限（最大 `Integer.MAX_VALUE`）；全局游标跨连接共享且无 ACL 键过滤；`HSCAN` 同样存在正则 ReDoS 与 `(int)` 截断；缺失 **`SSCAN`** 与 **`ZSCAN`**。 |
| **`B2-P1-7`** | P1 | **实锤** | `SetRangeCommand.java:38-41`<br>`SetFamilyCommand.java:176,220-256`<br>`BitCommand.java:24,63-75`<br>`AppendCommand.java:39-40`<br>`ListCommand.java:282` | `SETRANGE` 上限为 `Integer.MAX_VALUE`（2 GiB），64 MiB 直接分配；`SRANDMEMBER` 负 `count` 无上限、空集合调用 `random.nextInt(0)` 抛未捕获 `IllegalArgumentException` 致断连、`Long.MIN_VALUE` 取反溢出；**关联发现**：`SETBIT` 允许 `MAX_BIT_OFFSET = 2^32 - 1`（单次 512 MiB `byte[]` 分配 OOM）；`APPEND` 无长度上限；`LPOP`/`RPOP`/`SPOP` 的 `(int) parseLong` 存在 32 位截断溢出。 |
| **`B2-P1-8`** + **`B2-P1-12`** | P1 | **实锤** | `PubSubCommand.java:59-106`<br>`ConnectionSubscriber.java:13-65`<br>`PubSubBroker.java:80-105,143-162`<br>`CommandHandler.java:599-616` | ① `PubSubCommand` 外层多包一层 `RespArray`（`*1\r\n*3...`）致 `redis-py` `IndexError`，且第 3 元素返回频道订阅人数而非本连接总订阅数、不支持 0 参 `UNSUBSCRIBE`；② **`ConnectionSubscriber.onMessage` 从不唤醒 Netty `EventLoop` 异步推送**（`drainPubSub` 仅在客户端发新命令时顺带执行），真实订阅客户端收不到实时推送；③ `ConnectionSubscriber` 仅按条数 `1024` 限流而无字节预算（4 慢订阅者 × 32KB 致 RSS `+39.3 MiB`）；④ `PubSubBroker.patternMatches()` 每次 `publish` 重编正则（CPU/ReDoS）。 |
| **`B2-P1-9`** | P1 | **实锤** | `HelloCommand.java:64-68,92-104`<br>`ServerVersion.java:10,15-19` | `HELLO 3` 将 `proto` 编成 `RespBulkString("3")`（`$1\r\n3\r\n`）而非 `RespInteger(3)`（`:3\r\n`），致 `redis-py 8.1.0` / Lettuce / go-redis 握手失败；`version` 硬编码 `"3.4.0"` 未调用 `ServerVersion.current()`；`HELLO ... SETNAME` 解析后直接丢弃；缺标准 `id` 与 `role` 字段。 |
| **`B2-P1-10`** | P1 | **实锤** | `SetCommand.java:22-47`<br>`ClientCommand.java:13-46`<br>`RuntimeConfigBridge.java:66-77`<br>`ConfigCommand.java:44-63`<br>`DelCommand.java:11-35`<br>`CommandCatalog.java:22-154`<br>`CommandCommand.java:19-63` | ① `SET` 仅接受 2 参或 4 参（`EX`/`PX`），拒绝 `NX`/`XX`/`EXAT`/`PXAT`/`KEEPTTL`/`GET` 组合（阻断分布式锁）；② 缺 `SELECT`（阻断 Spring/Celery 连接池 `SELECT 0` 握手）；③ `CLIENT SETNAME` 不保存会话态、`GETNAME` 恒返 `nil`、缺 `CLIENT ID` / `CLIENT LIST`；④ `RuntimeConfigBridge.snapshot()` 缺 `appendonly` 致 `redis-benchmark` 报 `failed to fetch CONFIG`；⑤ 缺 `UNLINK`、`RENAME`、`INCRBYFLOAT`（及 `SSCAN`/`ZSCAN`）。 |
| **`B2-P1-11`** | P1 | **实锤** | `WALShard.java:246,484,514,521,746,796,822,846,865,901`<br>`WALManager.java`<br>`ManagementHttpServer.java:168-195` | `WALShard` 无 `Logger` 字段、无写错计数；全部 `IOException`（含 `ENOSPC` / `EROFS`）直抛 `WalWriteException` 且 `CommandHandler` 不打日志；后台 `EVERY_SEC` `flushQuietly()`（L796）直接吞掉 `IOException`；`/metrics` 缺少 `tieringkv_wal_write_errors_total`。注：`slf4j-api` 已在父 `pom.xml:233-237` 声明，零新增依赖。 |
| **新增复核 1** | P1 | **实锤** | `SetFamilyCommand.java:64-116,169-218` | `sadd()` L81 返回 `decode(result).size()`（集合总基数）而非本次新增元素数；`SetCommandFamilyTest` 仅对空键测过一次 `SADD` 漏检。关联发现：`srem()`（L94-112）与 `spop()`（L184-198）均存在 `update` 外预读的 TOCTOU 竞态。 |
| **新增复核 2** | P1 | **实锤（3 根因）** | `CommandHandler.java:208-214,618-656`<br>`RespDecoder.java:101-119`<br>`TieringKvServer.java:85` | 报告 07 `500 × 2KB` 流水线下 `A1_ZGC_DEFAULT` 偶发 `Connection closed by server` 且服务端存活无日志，实勘确认 3 处直接隐患：① `userEventTriggered(READER_IDLE)`（L209-211）在 `inflight > 0 \|\| !deferred.isEmpty() \|\| readPaused` 时仍盲目 `ctx.close()`；② `exceptionCaught()`（L640-649）仅判顶层 `cause instanceof OutOfMemoryError`（漏解包 `DecoderException` 包裹的 `OutOfDirectMemoryError`），且 `else { ctx.close(); }`（L648）**零日志静默断连**；③ `mapFailure()`（L634）对非白名单异常静默关闭连接且零日志。 |
| **新增复核 3** | P2 / 决策项 | **实锤（含 OOM 隐患）** | `ScriptCommand.java:26-93`<br>`ScriptCommandFamilyTest.java:33-74` | `EVAL`/`EVALSHA` 返回 `NOT_AVAILABLE`，但 `SCRIPT LOAD` 按 `ADR-0340` 存 `byte[]` 并返回 SHA-1（既有 `ScriptCommandFamilyTest` 显式断言此行为）。实勘发现两处问题：① **安全 OOM 漏洞**：`ConcurrentHashMap<String, byte[]> scripts` 无条数与字节上限，可被恶意 `SCRIPT LOAD` 打爆堆内存；② **生态语义不一致**：易误导 Redisson 等框架先 `SCRIPT LOAD` 成功再在 `EVALSHA` 阶段报错（见第 4 节权衡 3）。 |
| **CI 附带核查** | CI 绿灯 | **已在基线清零** | `develop @ c04a848f`<br>`deploy/Dockerfile:25`<br>`deploy/Dockerfile.operator:23`<br>`console-server/Dockerfile:16` | `c04a848f` 已将运行期基础镜像锁定至 `eclipse-temurin:25-jre-noble`，`container-image-scan` 4/4 镜像全绿、`.trivyignore = 0`。本次 Step 4 **跳过重复 Dockerfile/Trivy 改动**。 |

### 1.2 4 组统一根因归并

1. **主题 A：网络入站/出站背压与连接稳定性（`B2-P0-1`、`B2-P0-2`、`B2-P1-8` 慢订阅、新增复核 2）** — 补齐「入站查询缓冲上限 + 解码切片让渡 → Netty `isWritable()` 读写联动 + `ResponseBatcher` 字节阈 → `client-output-buffer-limit` 硬断连 → `READER_IDLE` 活跃保护与断连可观测日志」完整闭环。
2. **主题 B：协议规范与框架生态兼容（`B2-P1-9`、`B2-P1-8/12` `SUBSCRIBE` 帧与实时推送、`B2-P1-10`、`SetFamilyCommand.sadd()`、`SCRIPT LOAD`）** — 修通 `HELLO 3`、标准 3 元素 `SUBSCRIBE` 与 EventLoop 异步推送、`SET NX|XX EX|PX|EXAT|PXAT|KEEPTTL GET`、`SELECT 0`、`CLIENT SETNAME/GETNAME/ID/LIST`、`CONFIG GET appendonly`、`UNLINK`、`RENAME`、`INCRBYFLOAT`、`SSCAN`、`ZSCAN`、`SADD` 返回值与 `SCRIPT` 有界化/一致性。
3. **主题 C：安全鉴权、阻塞命令生命周期与数据/内存边界（`B2-P1-1`、`B2-P1-2`、`B2-P1-3`、`B2-P1-4`、`B2-P1-5`、`B2-P1-6`、`B2-P1-7`）** — 有序 ACL 规则引擎与二进制安全键提取、复合 Codec 全量边界校验与单集合上限、`MGET`/`GETDEL`/`RPOPLPUSH` 类型守卫、`BLPOP`/`BRPOP` 断连取消与即时唤醒、`SCAN` 零全库快照游标 + 线性时间无 ReDoS Glob、字符串/随机/弹出数量硬边界。
4. **主题 D：`ENOSPC` 可观测性与 CI 26/26 收口（`B2-P1-11` + `container-image-scan`）** — `WALShard` 限频 `ERROR` 日志 + `tieringkv_wal_write_errors_total` 指标，及 CI 容器扫描 26/26 全绿修复。

### 1.3 实勘提前暴露的 5 处既有单测契约约束（严禁静默修改，需 ADR 明确授权）

| 既有单测位置 | 现有断言内容 | 冲突原因与处理方式 |
| :--- | :--- | :--- |
| `SecurityAndRuntimeConfigIntegrationTest.java:85-89` | 断言 `HELLO 3` 返回 `%4` 且循环 `8` 次每次读 `2` 行（假设全为 Bulk String） | 旧测试按 Bug 版 `$1\r\n3\r\n` 编写；修复 `proto` 为 `:3\r\n`（1 行）及新增 `id`/`role` 后，必须将该测试的裸 Socket 读取器升级为标准 RESP3 Map 解析并断言 `proto == :3`、`version == ServerVersion.current()`。 |
| `Resp3CompatibilityTest.java:90-96`（及同源 `Resp3FullTypeWireTest.java:67-79`） | 断言无会话 `HELLO 3` 返回 `RespArray` 长度 `hasSize(8)` / `%4` / `*8`，以及 `CONFIG GET *` 返回 `%5` / `*10` | 采纳权衡 2 选项 1（新增 `id`、`role` 凑齐 6 对 = 12 元素）与 `appendonly`（6 对）后，同步更新为 `hasSize(12)` / `%6` / `*12` 并验证 `proto` 为 `RespInteger(3)`。 |
| `PubSubBrokerTest.java:117-139` | 断言 `SUBSCRIBE a b` 返回 `[[subscribe,a,1],[subscribe,b,1]]`，`PSUBSCRIBE user:*` 返回 `[[psubscribe,user:*,1]]` | 旧测试断言的是引发 `redis-py` `IndexError` 的双层嵌套错误格式；修复为标准 3 元素顶层帧后，同步更新该单测断言标准 3 元素帧格式（并在 TCP 集成测试验证多频道发出 N 个独立 `*3` 帧）。 |
| `CommandCatalogTest.java:16,35`（及同源冻结数断言 `VectorCommandTest.java:114`、`Phase55ProductionBaselineTest.java:20`、`ReleaseV33Test`~`ReleaseV37Test`） | 断言默认目录 `hasSize(129)`、默认注册表 `isEqualTo(132)` | 新增 `select`、`unlink`、`rename`、`incrbyfloat`、`sscan`、`zscan` 6 条命令后，同步递增至 `135` / `138`（仍保留精确冻结数量断言与唯一性断言，**不弱化**）。 |
| `AdminCommandTest.java:235` | 断言 `CONFIG GET *` 返回 `5` 对参数 | `RuntimeConfigBridge.snapshot()` 补齐 `appendonly` 后为 `6` 对，同步更新为 `6` 并新增 `appendonly -> 1` 用例。 |
| `ScriptCommandFamilyTest.java:33-74` | 断言 `SCRIPT LOAD` 返回 40 位 SHA-1 且 `SCRIPT EXISTS` 返回 `[1]` | 按权衡 3 选项 1（Fail-Fast 返回 `NOT_AVAILABLE`）同步更新断言（已获 Tech Lead 显式授权）。 |

### 补充批准红线（Tech Lead Go 拍板）

1. **既有单测契约更新白名单**：仅授权同步更新上述 6 处既有单测文件（`SecurityAndRuntimeConfigIntegrationTest`、`Resp3CompatibilityTest`、`PubSubBrokerTest`、`CommandCatalogTest`、`AdminCommandTest`、`ScriptCommandFamilyTest`），严禁静默修改任何其他旧断言。
2. **Pub/Sub 高扇出与正则缓存红线**：`ConnectionSubscriber.onMessage()` 唤醒 EventLoop 必须使用 `AtomicBoolean` 合并调度，防止高扇出逐条 `execute()` 打爆队列；`PubSubBroker` 在 `PSUBSCRIBE` 时预编译并缓存正则/匹配器，严禁每次 `PUBLISH` 重复编译。
3. **跨分片锁序与游标排序红线**：`SET` 组合选项保持单 `L3(keyLock)` 原子性并复用 Batch 1 `TK\x00` 隔离；`RENAME` 跨分片必须按统一键序加锁防死锁并保留 TTL；`SCAN`/`SSCAN`/`ZSCAN` 的 `byte[] lastKey` 游标严格使用无符号字典序（`Arrays.compareUnsigned`）对齐 `StorageIterator`。

---

## 2. Non-goals（本次严禁触碰范围）

- 严禁重构或变更磁盘持久化格式：WAL v1/v2、SSTable v1/v2、`checkpoint.bin` v1/v2、`TKCL v1`、`TKML v1-v2`、`TK\x00..TK\x08` 编码头格式保持 100% 字节兼容。
- 严禁触碰 Stage 3（`v7.3.0`）目标范围：不做 `SSTableReader` `pread` 切换、不做 `AdaptiveCompactionRateLimiter`、不做 `--profile=compact` / Slab `MemTable`、不做 L0 早期/墓碑 Compaction 触发器。
- 严禁触碰已验证零缺陷热路径底层核心：`DirectBufferPool`、`BlockCache`、`MvccStorageEngine`、`CompactionRateLimiter`、`SSTableReader`/`SSTableWriter`、`RespEncodedBuf` 堆外所有权边界。
- 严禁触碰 `tiering-cluster` 未接线原型及 Batch 3 分布式范围（Multi-Raft / 2PC / `RegionManager` / `SplitController` / `MergeController` / `StreamingMigrator`）。
- 严禁引入 Lua 引擎（维持无 Lua 运行时声明），严禁扩张新多模型功能（如 `TS.ADD *` 或 `MEMORY USAGE` 列为低优先非本次阻塞项），严禁在 `tiering-storage` 引入任何新第三方依赖。

---

## 3. Invariants（系统不变量与工程红线）

1. **WAL-Before-Apply 与 `ENOSPC` Fail-Closed（`ADR-0350`）**：新增 `AtomicStringOps.setConditional` 与 `RENAME` / `INCRBYFLOAT` / `GETDEL` 严守先 WAL 落盘再改热层再写冷墓碑；`WALShard` 限频日志绝不吞咽异常或破坏 Fail-Closed，且打日志严禁持 `L5a`/`L5b` 锁或阻塞写路径。
2. **严格 7 层无环锁序**：`L1(backgroundTierLock) -> L1.5(demotionLock) -> L2(checkpointLock) -> L3(keyLock[0..255]) -> L4(ColdStorageEngine.rwStripes[0..15]) -> L5a(WALShard.ioLock) -> L5b(WALShard.shardLock) -> inFlightLock`，以及 `L3 -> MemTable.segment.lock`；新增 `setConditional` 在单一 `L3` 内完成冷热原子判存与写盘，严禁引入锁序反转。
3. **RESP 响应严格 FIFO 与零堆外泄漏**：无论触发 `autoRead=false`、内联降级延迟队列、`client-output-buffer-limit` 强断还是异常关闭，必须保证正常连接的响应顺序 = 请求顺序，且所有在途/乱序 `RespEncodedBuf` 与 `ResponseBuffer` 在 `channelInactive`/强断时 100% 释放（`P0-10` 零泄漏、零 UAF）。
4. **热路径性能与虚拟线程红线**：Wave 11C `SA_HOT_GET (c=64, P=16)`、`SA_COLD_GET_ZIPF`、`FastRespCommand` 零分配快路径与默认免密 `AclPolicy.authorizeSingleKey` 快路径不得出现实质退化；全链路 `jdk.VirtualThreadPinned = 0`（`ConnectionSubscriber` 改用 `ReentrantLock` 或无锁结构避免在虚拟线程持 `synchronized` 调 IO）。
5. **模块边界红线**：遵守 `command` 层不依赖 `network` 层的包隔离约束（`ConnectionContext` 通过回调接口 `PubSubPushSink` 与客户端元信息记录与 `CommandHandler` 桥接，零反向依赖）。
6. **测试不可静默弱化**：除第 1.3 节明确列出并获 Tech Lead 审批的 5 处旧缺陷/冻结数契约更新外，严禁删除或弱化任何既有断言。

---

## 4. Design Options & Trade-offs（待 Tech Lead 拍板的 4 个权衡项）

### 权衡 1：慢消费者抗 OOM 防护架构（`B2-P0-2` + `B2-P1-8`）

| 选项 | 方案概要 | 复杂度 | 风险 | 内存收益与兼容 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | **三道防线联动**：① `RespDecoder` 每切片最多解码 `64` 条帧（让渡事件循环使 `autoRead=false` 即时生效）；② `CommandHandler` 监听 `channelWritabilityChanged` + `isWritable()` 联动 `autoRead`（低水位 `64 KiB` / 高水位 `512 KiB`）+ `ResponseBatcher` 增加 `256 KiB` 字节刷盘阈 + 不可写时停内联 GET 改入有界 `deferred`；③ `client-output-buffer-limit` 硬断连（普通连接 `8 MiB`、Pub/Sub 连接 `4 MiB`）+ `ConnectionSubscriber` `1 MiB` 字节预算 + 限频 `WARN` 与 Prometheus 计数 | 中 | 低 | 16 慢消费者 RSS 增幅压至 `< 32 MiB`（远低于 `< 128 MiB` 红线），正常快客户端 `P=16/64` 零额外分配、零吞吐损耗 |
| **选项 2** | 仅靠 `isWritable()` 暂停 `autoRead`，不设硬断连与 `RespDecoder` 切片 | 低 | 中高 | 单 TCP 包塞满 `500 × GET 64KB`（理论响应 32 MiB）仍在一次 `decode()` 全部灌入出站队列；Pub/Sub 服务端主动推送无入站流量可暂停，仍会 OOM |
| **选项 3** | 在 `CommandHandler` / `PubSubBroker` 写入前阻塞等待可写 | 低 | 高 | 直接阻塞 Netty EventLoop 或发布者分片线程，引发全服雪崩与头阻塞 |

> **推荐**：**选项 1**。

### 权衡 2：`HELLO 3` 响应字段集（`B2-P1-9`）

| 选项 | 方案概要 | 复杂度 | 风险 | 生态兼容与测试影响 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | 修复 `proto` 为 `RespInteger(version)`、`version` 改为 `ServerVersion.current()`，并补齐标准字段 `id`（`RespInteger(connId)`）与 `role`（`"master"`）共 6 对（`%6`），且 `HELLO ... SETNAME` 真正写入会话名 | 极低 | 低 | 100% 对齐 Redis 6/7 `HELLO 3` 规范（`redis-py 8.1` / Lettuce 6+ / go-redis v9 / `cloud-gate.sh` 全通过）；需同步更新第 1.3 节的 2 处测试（`SecurityAndRuntimeConfigIntegrationTest:85` 与 `Resp3CompatibilityTest:93`） |
| **选项 2** | 仅保持 4 对（`%4`），只改 `proto` 为整数与 `version` 动态化，不补 `id`/`role` | 极低 | 低 | 仍需修改 `SecurityAndRuntimeConfigIntegrationTest:86-89`（因为 `:3` 从 2 行变 1 行），但缺少 `id`/`role` 可能导致部分客户端探测降级 |

> **推荐**：**选项 1**。

### 权衡 3：无 Lua 运行时下 `SCRIPT LOAD` 的一致性处理（报告 14 新增复核 3）

| 选项 | 方案概要 | 复杂度 | 风险 | 语义诚实度与测试影响 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | **语义诚实 Fail-Fast**：`SCRIPT LOAD` 与 `EVAL`/`EVALSHA` 保持一致，直接返回 `ScriptCommand.NOT_AVAILABLE`（`-ERR scripting engine not available in this build (no Lua runtime)`），彻底杜绝框架误判 Lua 可用及无界内存缓存；`SCRIPT EXISTS` 返回全 `0`、`SCRIPT FLUSH` 返回 `+OK` | 极低 | 低 | 语义 100% 诚实、0 内存占用；需获批更新 `ScriptCommandFamilyTest:33-74` 中 3 处 `SCRIPT LOAD` 断言 |
| **选项 2** | **保留 `ADR-0340` 存量契约 + 去载荷防 OOM**：继续允许 `SCRIPT LOAD` 返回 40 位 SHA-1，但**绝不保存原始脚本 `byte[]`**（仅保存上限 `1024` 条的 FIFO `Set<String> loadedShas`，单输入限 `64 KiB`） | 极低 | 低 | `ScriptCommandFamilyTest` 0 改动全绿且彻底封堵 OOM 漏洞；缺点是客户端仅凭 `SCRIPT LOAD` 仍无法提前感知无 Lua 运行时 |

> **推荐**：**选项 1**（若 Tech Lead 希望严格零改 `ScriptCommandFamilyTest`，则无缝采纳选项 2）。

### 权衡 4：单请求 / 单字符串 / 单集合默认安全上限（`B2-P0-1`、`B2-P1-1`、`B2-P1-7`）

| 选项 | 推荐默认阈值（均支持 `-D` / ENV 覆盖） | 评估 |
| :--- | :--- | :--- |
| **选项 1（推荐）** | `maxQueryBufferBytes = 32 MiB`、`maxBulkLength = 16 MiB`、`maxArrayLength = 65_536`、`maxStringLength = 16 MiB`（约束 `SETRANGE`/`SETBIT`/`APPEND`）、`maxCollectionElements = 65_536`、`maxCollectionBytes = 16 MiB`、`maxRandomCount = 4_096`（`SRANDMEMBER`）、`maxScanCount = 10_000` | 报告 04 `4 MiB` 大值与所有存量单测 100% 通过；`cloud-gate.sh` 64 MiB `SETRANGE` 与 `-10000` `SRANDMEMBER` 全部精准拦截；`1C1G` 单连接恶意大包无法打爆堆/直接内存 |
| **选项 2** | 更激进小限额（`maxBulkLength = 4 MiB`、`maxCollectionElements = 10_000`） | 可能误伤正常 `5–10 MiB` 缓存对象或中等规模 Hash/ZSet |

> **推荐**：**选项 1**。

---

## 5. Detailed Design（4 大主题精确改造设计）

### 主题 A：网络防 OOM 背压、入站上限与连接稳定性（`B2-P0-1`、`B2-P0-2`、新增复核 2）

1. **`RespDecoder.java`（入站防 OOM + 切片让渡）**
   - 构造支持可配置上限 `ProtocolLimits`（默认 `maxQueryBufferBytes = 32 MiB`, `maxBulkLength = 16 MiB`, `maxArrayLength = 65_536`, `maxDecodeBatch = 64`；保留无参/`(boolean)` 构造函数零破坏兼容）。
   - `decode()` 入口先检 `in.readableBytes() > maxQueryBufferBytes` -> 立即抛 `RespProtocolException("max query buffer length exceeded")` 触发协议报错并关闭连接，阻断 `ByteToMessageDecoder` 无界累积。
   - `parseBulkString()` / `readFastBulkBytes()` 检查 `length > maxBulkLength`；`parseArray()` 检查 `length > maxArrayLength` 且对单帧累计解码字节设上限 `maxQueryBufferBytes`（防止 `*65536` × `16 KiB` = `1 GiB` 绕过单 Bulk 限制）。
   - `decode()` 循环增加 `if (ctx != null && out.size() >= maxDecodeBatch) return;`：当 `ctx != null` 且已解出 64 条命令时立即交由 `ByteToMessageDecoder.callDecode()` 派发给 `CommandHandler`；若 `CommandHandler` 将 `autoRead` 置为 `false`，Netty 立即终止本轮解码并停止继续读 socket！对正常 `P=1..64` 零开销。
2. **`ResponseBatcher.java` & `ResponseBuffer.java`（字节级刷盘阈）**
   - `ResponseBuffer` 增加 `readableBytes()`；`ResponseBatcher` 新增 `maxBatchBytes`（默认 `256 KiB`），`onAppended()` 与 `offer()` 在 `pending >= batchThreshold || buffer.readableBytes() >= maxBatchBytes` 时立即刷出，避免单块 `ResponseBuffer` 攒出 `64 × 64 KiB = 4 MiB` 尖刺。
3. **`CommandHandler.java` & `TieringKvServer.java`（双向背压 + 硬熔断 + 活跃读超时保护 + 诊断日志）**
   - **双因 `autoRead` 暂停**：拆分 `boolean inflightPaused` 与 `boolean writePaused`；统一 `updateAutoRead(ctx)` 仅当 `!inflightPaused && !writePaused` 时开启 `autoRead=true`。
   - **覆写 `channelWritabilityChanged(ChannelHandlerContext ctx)`**：根据 `ctx.channel().isWritable()` 更新 `writePaused`；当恢复可写时调用 `drainDeferred(ctx)` 并 `updateAutoRead(ctx)`；若仍不可写且触发硬限则断开慢连接。
   - **内联 `GET` 守卫**：`channelRead()` 中，当 `writePaused || !ctx.channel().isWritable()` 时，**禁止走 `tryHandleInlineGet` 且禁止继续派发新任务**，将本切片剩余已解命令压入 `deferred`（受 `maxDeferredPerConnection = maxInflightPerConnection` 保护，超限按慢消费者断连），并同步检查出站堆积字节。
   - **硬断连（`client-output-buffer-limit`）**：通过 Netty 公共 API 估算当前出站待写字节：
     `pendingOut = ch.isWritable() ? 0L : (highWaterMark + ch.bytesBeforeWritable())`（再叠加 `batcher.buffer().readableBytes()`）；一旦超过 `hardLimit`（普通连接默认 `8 MiB`，Pub/Sub 订阅连接默认 `4 MiB`）或持续不可写超过软限宽限期（`2 MiB` 持续 `>= 5s`），立即记录限频 `WARN`（含远端地址、连接 ID、pendingBytes）、递增 `metrics.slowClientDisconnected()`（暴露 Prometheus `tieringkv_slow_client_disconnects_total`）、`sequencer.releaseAll()`、`batcher.close()` 并 `ctx.close()`。
   - **报告 07 连接异常收口**：
     - `userEventTriggered(READER_IDLE)`：当 `inflight > 0 || !deferred.isEmpty() || readPaused || context.isSubscribed()` 时**严禁误杀活跃/慢等待/订阅连接**；仅对真正空闲连接执行 `ctx.close()`。
     - `exceptionCaught()`：递归解包根因检查 `OutOfMemoryError`（含 `OutOfDirectMemoryError`）；所有非正常关闭分支均输出带 `remoteAddress` / `connId` / `inflight` / `deferred` / 异常栈的限频 `WARN`/`ERROR` 并递增 `metrics.unexpectedDisconnect()`（`tieringkv_unexpected_disconnects_total`）；`mapFailure()` 命中 `ERR internal error` 时同样打印 `WARN` 日志。

### 主题 B：协议与生态兼容 + Pub/Sub 实时推送与背压（`B2-P1-8/12`、`B2-P1-9`、`B2-P1-10`、`SADD`、`SCRIPT`）

1. **`HelloCommand.java`（`B2-P1-9`）**
   - `version` 使用 `ServerVersion.current()`；`proto` 使用 `new RespInteger(version)`；补齐 `id`（`new RespInteger(context != null ? context.id() : 0L)`）与 `role`（`new RespBulkString("master")`）；`SETNAME` 选项写入 `context.setClientName(...)`（复用客户端名合法性校验）。
2. **`PubSubCommand.java`、`ConnectionSubscriber.java`、`PubSubBroker.java`、`ConnectionContext.java`、`CommandHandler.java`（`B2-P1-8` + `B2-P1-12`）**
   - **标准 3 元素帧与多频道线协议**：
     - `ConnectionContext` 跟踪本连接已订阅频道集合与模式集合（用于返回 Redis 规范的「本连接当前总订阅数」，并支持 0 参 `UNSUBSCRIBE`/`PUNSUBSCRIBE` 退订全部）。
     - 单频道 `SUBSCRIBE ch` 直接返回 3 元素帧：`RESP2` 为 `RespArray(["subscribe", "ch", :total])`，`RESP3` 为 `RespPush("subscribe", ["ch", :total])`（或 `RespArray` 兼容 `cloud-gate.sh` 与 `redis-py`，注：`cloud-gate.sh` 在 RESP2 连接发 `SUBSCRIBE` 断言 `*3`，`redis-py` RESP2 期望 `*3`、RESP3 期望 `>3` 或 `*3`）。
     - 多频道 `SUBSCRIBE ch1 ch2`：第 1 帧作为命令返回值，其余 `N-1` 帧按序排队进 `ConnectionContext` 附加响应队列，由 `CommandHandler` 在写出命令响应后**同批次顺序刷出 N 个独立顶层 3 元素帧**，彻底告别 `*2\r\n*3...\r\n*3...` 错帧。
   - **实时异步推送**：
     - `ConnectionContext` 提供包隔离的 `PubSubPushListener`（`void onPubSubAvailable()`），由 `CommandHandler.channelActive` 绑定为 `ctx.executor().execute(this::flushAsyncPubSub)`，并通过 `AtomicBoolean pushScheduled` 合并突发推送（高扇出仅触发 1 次 EventLoop 唤醒，零锁竞争、零虚拟线程 pinning）。
     - `CommandHandler.flushAsyncPubSub()` 排空消息编码为 RESP2 `*3 ["message", ch, payload]`（全 BulkString，与 Redis 一致）或 RESP3 `>3 ["message", ch, payload]`；写出前检查 `ctx.channel().isWritable()` 与 Pub/Sub `client-output-buffer-limit`（`4 MiB` 硬限），超限即记 `WARN`、递增加速指标并断开慢订阅者。
   - **每订阅者字节预算**：
     - `ConnectionSubscriber` 改用 `ReentrantLock` 保护队列（避免 `synchronized` 钉死虚拟线程），维护 `long queuedBytes` 与 `long maxQueuedBytes`（默认 `1 MiB`，可配置）；新消息入队前若单条超过 `maxQueuedBytes` 直接丢弃计数，若 `queuedBytes + msgBytes > maxQueuedBytes` 或 `size >= capacity` 持续淘汰最旧消息直至满足预算并累计 `dropped`（`tieringkv_pubsub_dropped_messages_total`）。
   - **`PubSubBroker.patternMatches()`**：替换为线性时间无正则 `GlobMatcher.matches()`（支持 `*`/`?`/`\`/`[...]`），彻底消除每次 `publish` 编译正则的 CPU 与 ReDoS 风险。
3. **`SetCommand.java` + `AtomicStringOps` 全链原子条件写（`B2-P1-10`）**
   - `AtomicStringOps` 新增 `SetCondition { ALWAYS, IF_ABSENT, IF_PRESENT }`、`SetResult(boolean applied, byte[] previousValue)`、`long KEEP_TTL = -2L` 及 `setConditional(byte[] key, byte[] value, long ttlMillis, SetCondition condition)`：
     - `MemTable` 在单段写锁内原子判断存在性（`liveOrNull`）、校验 `KEEP_TTL` / `EXAT` / `PXAT`、返回旧值并写入；
     - `WALStorageEngine` 在单 `L3` 内先判条件再写 1 条 WAL（条件不满足 0 WAL 写入；`ttl <= 0 && ttl != NO_TTL && ttl != KEEP_TTL` 按 `DELETE` 记 WAL 严防复活）；
     - `TieringReadStorageEngine` 在单 `L3` 内统一检查热层 + 墓碑 + 冷层，一次 WAL 落盘 + `postApply` 冷删（支持冷键 `NX` 不覆盖、冷键 `XX` 覆盖、冷键 `KEEPTTL` 保留原 TTL、冷键 `GET` 返旧值）；
     - `AbstractStorageDecorator`、`HotKeyStorageEngine`（写前/写后缓存失效）、`TieringStorageEngine`（`L3` 外背压检查）、`VectorIndexSyncStorageEngine` 完整透传。
   - `SetCommand` 支持 Redis 完整选项解析：`[NX|XX]`、`[EX s | PX ms | EXAT s | PXAT ms | KEEPTTL]`、`[GET]`（互斥选项如同时传 `NX`+`XX` 或 `EX`+`PX` 返回 `-ERR syntax error`；`GET` 遇非 String 旧值返回 `-WRONGTYPE` 且不改写键；条件未满足返回 `RespNull.BULK_STRING`；满足返回 `+OK` 或旧值）。
4. **其余高频兼容命令与 `SADD` 修复**
   - **`SelectCommand`（新增）**：`SELECT 0` -> `+OK`，`SELECT <非0整数>` -> `-ERR DB index is out of range`，非整数 -> `-ERR value is not an integer or out of range`。
   - **`ClientCommand` + `ConnectionContext`（升级）**：`ConnectionContext` 新增全局单调 `id`、`clientName`、`remoteAddress`、`connectedAtMillis`、`lastCommandAtMillis`、`lastCommandName`，并通过轻量静态 `ConcurrentHashMap<Long, ConnectionContext>` 登记活跃连接（`channelActive` 注册、`channelInactive` 注销）；支持 `CLIENT SETNAME`（校验无空格/控制字符，空串清空；无上下文时兼容 `AdminCommandTest` 返回 `OK`/`nil`）、`CLIENT GETNAME`、`CLIENT ID`、`CLIENT LIST`。
   - **`RuntimeConfigBridge` & `ConfigCommand`**：`snapshot()` 新增 `"appendonly" -> "yes"`（可配置 `BooleanSupplier`，默认 `true`）；`CONFIG GET` 兼容多模式参数（`args.size() >= 2`）。
   - **`UNLINK`**：复用 `DelCommand` 注册 `"unlink"`（并加入 `CommandHandler.needsSerialBarrier` 多键分支与 `CommandCommand.METADATA`）。
   - **`RenameCommand`（新增）**：`RENAME oldKey newKey`；同键存在返回 `+OK`、不存在返回 `-ERR no such key`；异键原样读取原始字节与剩余 TTL（无损兼容全部 String/转义 `TK\x00`/复合类型），写入 `newKey`（覆盖目标旧键并同步向量索引）后删除 `oldKey`；加入 `needsSerialBarrier`、`WriteCommands.EXPLICIT`、`AclPolicy` 双键提取与 `generic` 类别、`CommandCommand.METADATA`。
   - **`IncrByFloatCommand`（新增）**：基于 `TypeSupport.update()` 在单 `L3` 内校验 `ValueType.STRING`、`decodeString`、解析有限双精度/十进制拒绝 `NaN`/`Infinity`、计算新值并校验非 `NaN`/`Infinity`、格式化（去尾随零，对齐 Redis 风格）后 `encodeString` 写回保留 TTL；加入 `WriteCommands.EXPLICIT`、`AclPolicy` `string` 类别、`CommandCommand.METADATA`。
   - **`SetFamilyCommand.sadd()` / `srem()` / `spop()` 修复**：在 `TypeSupport.update()` 回调内精确统计新增/移除计数（`int[] added = new int[1]`），彻底修复 `SADD` 返回总基数的 Bug 并消除 `srem`/`spop` TOCTOU 竞态。
   - **`ScriptCommand`**：按权衡 3 Tech Lead 拍板落地（选项 1 统一 `NOT_AVAILABLE`，或选项 2 去载荷 + `1024` 上限 + `64 KiB` 输入上限）。

### 主题 C：安全鉴权、阻塞命令取消与数据边界（`B2-P1-1` ~ `B2-P1-7`）

1. **`AclPolicy.java`（`B2-P1-4` + `B2-P1-5`）**
   - **有序规则求值**：`UserRule` 持有不可变 `List<CommandRule> rules`（每条为 `ALL` / `CATEGORY(cat)` / `COMMAND(cmd)` + `allow` 布尔值），应用 `+@all` / `-@all` 时清空前序规则并重置基线 `allCommands`；`allowsCommand(cmd)` 从 `allCommands` 初值出发按规则顺序依次覆盖（最后一条匹配规则生效），彻底修复 `+get +config -@admin` 提权绕过及任意交错组合（如 `+@all -@admin +info -@admin`）。
   - **零开销默认快路径**：`UserRule` 预计算 `boolean unrestrictedAllowAll = enabled && allCommands && rules.isEmpty() && allKeys`，保证 `authorizeSingleKey`/`authorizeKeyPairs` 热路径仍为单次布尔判断。
   - **完备键提取与二进制安全 Glob**：补齐 `rename`（双键）、`watch`（全键）、`xread`/`xreadgroup`（解析 `STREAMS` 关键字后前半段键列表）；`globMatches(pattern, byte[])` 改用字节级线性时间 `GlobMatcher`（零 `UTF-8` 失真替换、零 `String` 分配、零 ReDoS）；更新 `KEYLESS_COMMANDS`/`CONNECTION_COMMANDS`/`READONLY_COMMANDS`/`string`/`set`/`generic` 类别表覆盖全部 6 条新增命令。
2. **复合 Codec 全量边界校验与集合上限（`B2-P1-1`）**
   - 在 `tiering-storage` 新增包内工具 `CodecBounds`：提供 `readCount(payload, offset, minBytesPerElement)`、`readLengthPrefixedBytes(payload, offset)`、`checkRemaining(payload, offset, needed)` 与可配置上限 `maxCollectionElements` / `maxCollectionBytes`。
   - 全量加固 `HashCodec`、`ListCodec`、`SetCodec`、`ZSetCodec`、`StreamCodec`（`decode`/`decodeAll`）与 `MultiModelCodec`（`decodeTimeSeries`/`decodeVector` 先检 `payload.length < 4`），预分配容量钳制为 `Math.min(count, 1024)`，越界/负值/残缺一律抛出 `IllegalArgumentException`；在 `CommandEngine.execute()` / 命令层捕获 `IllegalArgumentException`（仅限损坏值解码异常 `CorruptValueException`）转为清晰 `RespError`，绝不因坏数据崩溃或断连。
   - 写路径（`ListCommand`、`HashCommand`、`SetFamilyCommand`、`ZSetCommand`、`StreamCommand`）编码前校验元素数与字节上限，超限返回 `-ERR collection size limit exceeded`。
3. **跨类型隔离（`B2-P1-2`）**
   - `MgetCommand`：对 `value == null || TypedValueCodec.typeOf(value) != ValueType.STRING` 统一输出 `RespNull.BULK_STRING`（与 Redis `MGET` 规范及 `cloud-gate.sh` 100% 一致）。
   - `GetDelCommand`：改用 `TypeSupport.update()` 原子执行——若 `current == null` 返回 `null`；若 `TypedValueCodec.typeOf(current) != ValueType.STRING` 抛 `WrongTypeException`（零修改、零删除、返 `-WRONGTYPE`）；否则捕获旧值并返回 `null` 触发原子冷热删除。
   - `GetSetCommand`：校验并复用 `setConditional(key, encoded, NO_TTL, ALWAYS)` 在单 `L3` 内原子判类型+覆写返旧值，消除 TOCTOU；`ListCommand.rpoplpush()` 补齐 `catch (TypeSupport.WrongTypeException)`。
4. **`BLPOP` / `BRPOP` 断连取消与即时唤醒（`B2-P1-3`）**
   - `ConnectionContext` 新增 `AtomicBoolean closed` 与 `Set<Runnable> disconnectHooks`（线程安全）；`cleanup()` 置 `closed = true` 并立即执行全部取消钩子。
   - `BlockingListNotifier.awaitAnyPush()` 新增重载接收 `Supplier<Boolean> cancelled` 与可外部 `signal()` 的 `Waiter` 注册钩子，连接断开瞬间立即 `latch.countDown()` 唤醒虚拟线程，**零 50ms 延迟、零僵尸虚拟线程泄漏**。
   - `CommandEngine.awaitAndPopAsync()` 在循环前、唤醒后及**分片 worker 执行 `tryBlockingPopNow` 之前**三重检查 `captured.isClosed()`；一旦已断开立即退出，绝不消费队列元素。
   - `ListCommand.push()`（`LPUSH`/`RPUSH`）与 `pushSingle()`（`LMOVE`/`RPOPLPUSH`）写后立即调用 `BlockingListNotifier.notifyPush(key)`，消除 50ms 轮询延迟。
5. **`SCAN` 零快照游标 + `HSCAN` / `SSCAN` / `ZSCAN` 边界（`B2-P1-6`）**
   - `ScanCommand`：`ScanState` 仅保存 `byte[] lastKey`、`long createdAtMillis`、`String ownerUser`（总内存 `< 64 KiB`，根治 20 GiB 堆 OOM）；每轮调用最多扫描 `Math.min(Math.max(count, 100), MAX_SCAN_WORK)` 个键以防大库空匹配长时间阻塞，按无符号字节序跳过 `<= lastKey` 确保并发写删下单调收敛且零重复；结合当前用户 `AclPolicy` 过滤无权键；`COUNT` 上限钳制 `MAX_SCAN_COUNT = 10_000` 并拒绝非法/奇数参数。
   - 公共线性时间 `GlobMatcher` 统一替换 `ScanCommand.compileGlob`、`HashCommand.hscan` 与 `PubSubBroker.patternMatches`，消除全部正则 ReDoS。
   - 在 `SetFamilyCommand` 新增 `sscan`、在 `ZSetCommand` 新增 `zscan`（含 `[MATCH pat] [COUNT n]`，稳定排序分页、受 `MAX_SCAN_COUNT` 约束，`ZSCAN` 按 `member, score` 交替输出）。
6. **命令分配边界（`B2-P1-7`）**
   - `SetRangeCommand`、`BitCommand.setbit`、`AppendCommand` 统一校验结果字节长度 `<= maxStringLength`（默认 `16 MiB`），超限返回 `-ERR string exceeds maximum allowed size`。
   - `SetFamilyCommand.srandmember`：先处理 `ordered.isEmpty()` 直接返 `*0`；校验 `count == Long.MIN_VALUE || Math.abs(count) > maxRandomCount`（默认 `4_096`）返回 `-ERR value is out of range`。
   - `ListCommand.pop()` 与 `SetFamilyCommand.spop()`：使用 `long` 解析与范围校验，杜绝 `(int)` 截断溢出。

### 主题 D：`ENOSPC` 限频日志、指标与 CI 26/26 收口（`B2-P1-11` + `container-image-scan`）

1. **`WALShard.java` / `WALManager.java` / `ManagementHttpServer.java`（`B2-P1-11`）**
   - `WALShard` 增加 `Logger LOG = LoggerFactory.getLogger(WALShard.class)`、`LongAdder writeErrors = new LongAdder()` 与无锁限频状态（`AtomicLong lastErrorLogNanos`、`AtomicLong suppressedErrors`，限频窗口默认 `5s`）。
   - 新增辅助方法 `recordWriteError(String op, IOException e)`：原子递增 `writeErrors`，在**释放 `L5b`/`L5a` 之后（或锁外 `catch` 处）** 按限频窗口输出 `LOG.error("WAL {} failed on shard={} (suppressed={}): {}", op, shardId, suppressed, e.getMessage())`，覆盖 `appendSingleAndTrack`、`appendBatchAndTrack`、`drainAndCommitAsLeader`、`flushQuietly`（不再静默吞异常！）、`flushPendingCutBuffersAndForce`、`flushAndForce`、`rotate`、`appendClearBarrierLocked` 全 8 条路径。
   - `WALManager` 聚合暴露 `public long totalWriteErrors()`；`ManagementHttpServer.renderPrometheus()` 新增：
     - `tieringkv_wal_write_errors_total`（counter）
     - `tieringkv_slow_client_disconnects_total`（counter）
     - `tieringkv_unexpected_disconnects_total`（counter）
     - `tieringkv_pubsub_dropped_messages_total`（counter）
2. **`container-image-scan` Go CVE-2026-97050 / 97053**
   - 待用户回复 Go 时附带 CI 日志里的 `Target` / `PkgName` 路径，在 Step 4 精准升级对应基础镜像/OS 包或移除非必要二进制（严禁往 `.trivyignore` 添加例外），恢复远端 Linux CI **26/26 全绿**。

---

## 6. Kill Switch & Rollback Plan

- **零磁盘格式变更**：升级与回滚完全平滑，无需数据迁移。
- **全量运行期可调开关**（优先级 `JVM -D > ENV > 默认值`，非法值安全回退默认）：
  - 入站解码：`tieringkv.protocol.max-query-buffer-bytes` / `TIERING_PROTOCOL_MAX_QUERY_BUFFER_BYTES`（默认 `33554432` = 32 MiB）、`tieringkv.protocol.max-bulk-length`（默认 `16777216` = 16 MiB）、`tieringkv.protocol.max-array-length`（默认 `65536`）。
  - 慢消费者断连：`tieringkv.server.client-output-buffer-hard-limit-bytes` / `TIERING_CLIENT_OUTPUT_BUFFER_HARD_LIMIT_BYTES`（默认 `8388608` = 8 MiB，设为 `0` 仅保留 `autoRead` 背压不断连）、`tieringkv.server.pubsub-output-buffer-hard-limit-bytes`（默认 `4194304` = 4 MiB）、`tieringkv.pubsub.max-queued-bytes`（默认 `1048576` = 1 MiB）。
  - 命令/集合上限：`tieringkv.limits.max-string-bytes`（默认 `16777216`）、`tieringkv.limits.max-collection-elements`（默认 `65536`）、`tieringkv.limits.max-collection-bytes`（默认 `16777216`）、`tieringkv.limits.max-random-count`（默认 `4096`）、`tieringkv.limits.max-scan-count`（默认 `10000`）。
  - `WALShard` 日志限频：`tieringkv.wal.error-log-interval-ms`（默认 `5000`）。

---

## 7. Falsification Test Plan（Red → Green 证伪与差分测试）

每项缺陷均先编写在当前 `develop @ 46937e0d` 稳定复现失败的 Red 证伪测试，再落地最小化修复转 Green：

1. **Step 1 证伪套件（`Batch2NetworkBackpressureFalsificationTest` & `Batch2ProtocolLimitsFalsificationTest`）**
   - `B2-P0-1`：向 `RespDecoder` 注入超过 `maxQueryBufferBytes` 的慢速流、超长 Bulk、超大 Array、嵌套总字节爆炸帧，断言立即抛 `RespProtocolException` 并断开连接，无 OOM；单包 `200` 条流水线在 `autoRead=false` 时切片截断。
   - `B2-P0-2`：真实环回 TCP 启动 16 个不调用 `recv()` 的慢客户端持续流水线发送 `GET big64k`（3 秒），断言触发 `autoRead=false` + 慢连接熔断、`tieringkv_slow_client_disconnects_total >= 1`、服务端存活且新连接 `PING=PONG`、堆/直接内存增量可控。
   - 新增复核 2：`500 × 2KB` 随机二进制流水线连续 20 轮压测 + `timeout=1s` 下慢执行 `inflight > 0` 期间不断连 + 注入异常时验证日志与 `tieringkv_unexpected_disconnects_total` 埋点。
2. **Step 2 证伪套件（`Batch2ProtocolAndEcosystemCompatTest`）**
   - `B2-P1-9`：裸 TCP 验证 `HELLO 3` 返回 `%` Map、`proto` 严格为 `:3\r\n`、`version` 为 `ServerVersion.current()`（非 `3.4.0`）、含 `id`/`role`、`HELLO 3 SETNAME app1` 后 `CLIENT GETNAME` 返回 `app1`。
   - `B2-P1-8/12`：裸 TCP 验证单频道 `SUBSCRIBE ch` 返回标准 3 元素 `*3 ["subscribe","ch",:1]`、多频道 `SUBSCRIBE c1 c2` 返回两个独立 `*3` 帧；8 订阅者并发等待 `200` 条 `PUBLISH` 实时推送 `100%` 零丢失；慢订阅者灌入 `400 × 32KB` 触发字节预算丢弃/熔断，内存受控。
   - `B2-P1-10` + `SADD` + `SCRIPT`：覆盖 `SET NX|XX EX|PX|EXAT|PXAT|KEEPTTL GET`（含热键与冷键原子竞态并发锁测试）、`SELECT 0/1`、`CLIENT SETNAME/GETNAME/ID/LIST`、`CONFIG GET appendonly`、`UNLINK`、`RENAME`（含 String/Hash/ZSet/TTL/转义 `TK\x00` 键）、`INCRBYFLOAT`、`SSCAN`、`ZSCAN`、`SADD` 重复/增量写入精确返回新增数、`SCRIPT LOAD` 按拍板行为验证无 OOM。
3. **Step 3 证伪套件（`Batch2SecurityAndBoundsFalsificationTest` + 差分属性测试）**
   - `B2-P1-1`：向 5 个 Codec 注入 `count=0x7fffffff`、`length=-1`、`length=0x7fffffff`、截断载荷，断言全部快速抛出 `IllegalArgumentException`（零 OOM）；写路径超 `maxCollectionElements` / `maxCollectionBytes` 返回明确 `RespError`。
   - `B2-P1-2`：对 Hash/List/Set/ZSet 键执行 `MGET` 返回 `nil`（零 `TK\x01` 泄漏），执行 `GETDEL` 返回 `-WRONGTYPE` 且原键完好；`RPOPLPUSH` 对非 List 键返回 `-WRONGTYPE` 不断连。
   - `B2-P1-3`：真实 TCP 复现 `BLPOP q 5` -> `SO_LINGER(1,0)` 强断 `RST` -> `LPUSH q item1` -> `LLEN == 1 && LPOP == item1`（零吞元素），且 `BLPOP q 0` 断连后等待者集合清空零虚拟线程泄漏。
   - `B2-P1-4/5`：复现 `ACL SETUSER u on >p ~app:* +get +config -@admin` 拒绝 `CONFIG GET save`；验证 `RENAME`/`WATCH` 双键/多键 ACL 校验、二进制键 glob 匹配；**新增随机差分属性测试 `Batch2AclAndSetDifferentialTest`**（随机生成 500 组有序 ACL 规则序列对比参考模型 + 随机 1,000 步 `SET` 选项/类型操作序列对比内存参考模型）。
   - `B2-P1-6/7`：验证 `SCAN` 1000 次未完游标零全库快照膨胀 + ReDoS 模式 `*a*a*a*a*a*a*a*a*a*b` `< 5ms` 返回；验证 `SETRANGE` 64 MiB / `SETBIT` 512 MiB / `SRANDMEMBER -10000` / 空集合 `SRANDMEMBER -5` / `SRANDMEMBER Long.MIN_VALUE` / `LPOP`/`SPOP` 32 位溢出全部安全拦截。
4. **Step 4 证伪套件（`Batch2WalErrorObservabilityTest`）**
   - `B2-P1-11`：通过 `WALWriter.DiskIoHook` 注入 `IOException("No space left on device")` 覆盖单写、批写、`ALWAYS` Group Commit、`EVERY_SEC` `flushQuietly`、切段/强制刷盘，断言 `tieringkv_wal_write_errors_total` 精确递增、限频 `ERROR` 日志包含 `WAL` + `No space left on device` + `suppressed=`、且满足 Fail-Closed（热层零污染、已有键可读）。

---

## 8. Quantified Go/No-Go Gate & 4-Step Atomic Execution Plan

### 8.1 量化准出验收口径

| 门禁层 | 验收命令 / 检查项 | 硬性通过标准 |
| :--- | :--- | :--- |
| **本地 WSL2 单测 + 静态检查** | `mvn -B -pl tiering-protocol,tiering-storage,tiering-server,tiering-cluster -Dsurefire.excludedGroups=benchmark test spotbugs:check` | 4 核心模块全量非基准单测 0 失败、`SpotBugs High = 0`、`JaCoCo 4/4` 达标 |
| **热路径性能 & JFR 零回归** | `wsl-ab-jfr-bench`（3 轮交替 A/B） | `SA_HOT_GET (P=16)` / `SA_COLD_GET_ZIPF` 吞吐无统计显著回归、`jdk.VirtualThreadPinned = 0`、`err = 0` |
| **双云实机门禁（Batch 2 全绿）** | `./scripts/cloud-gate.sh --quick --stage=batch2` | 8/8 项全绿（`essd_health_basic`、`essd_client_compat` 7/7、`essd_security_poc` 5/5、`essd_slow_consumer_guard` RSS 增量 `< 128 MiB`、`essd_cold_redteam_21` 21/21、`essd_tmpfs_enospc` `log_errors >= 1`、`hdd_fsync_always_gc`、`hdd_crash_kill9_recovery`） |
| **远端 Linux CI** | GitHub Actions 全量流水线 | **26/26 全绿**（含 `jepsen-e2e`、`block-device-chaos`、`helm-cluster-pitr-kind-e2e`、`spotbugs-high`、`kernel-coverage-gate`、`security-scan`、`container-image-scan`） |

### 8.2 4 个原子 Step 施工方案（待 Tech Lead 回复 `Go` 后切分支执行）

1. **Step 1（`fix(network): enforce RESP query limits, Netty write backpressure, slow-client cutoff, and idle/disconnect guards`）**
   - 覆盖：`B2-P0-1`、`B2-P0-2`、新增复核 2（`RespDecoder`、`ResponseBuffer`、`ResponseBatcher`、`CommandHandler`、`TieringKvServer`、`MetricsRegistry`、`ManagementHttpServer`）+ Red → Green 证伪单测。
2. **Step 2（`fix(protocol,command): fix HELLO 3, Pub/Sub framing & push backpressure, SADD count, and framework compat commands`）**
   - 覆盖：`B2-P1-8/12`、`B2-P1-9`、`B2-P1-10`、`SetFamilyCommand.sadd()`、新增复核 3（`SCRIPT` 按拍板方案）、`AtomicStringOps.setConditional` + 同步更新第 1.3 节批准的既有测试契约 + Red → Green 证伪单测。
3. **Step 3（`fix(security,storage): enforce ordered ACL rules, codec/command bounds, BLPOP cancel, and stateless SCAN`）**
   - 覆盖：`B2-P1-1`、`B2-P1-2`、`B2-P1-3`、`B2-P1-4`、`B2-P1-5`、`B2-P1-6`、`B2-P1-7` + `Batch2AclAndSetDifferentialTest` 差分属性测试 + Red → Green 证伪单测。
4. **Step 4（`fix(wal): add rate-limited WAL error logging and Prometheus metrics`）**
   - 覆盖：`B2-P1-11`（`WALShard`/`WALManager`/`ManagementHttpServer`）+ 全量 WSL2 回归 + JaCoCo 4/4 + JFR A/B + `./scripts/cloud-gate.sh --quick --stage=batch2` 全绿验收 + `ADR-0404` 定稿更新（基线 `c04a848f` 已清零容器 CVE，跳过 Dockerfile 修改）。
