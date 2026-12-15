# ADR-0399: 集群内部 RPC 栈现代化（Epoll + 单 Future + 零克隆帧）、`TXN_GET` 二进制安全修复与 Gateway 无冲突异步读直通（`v7.2.0` Wave 11A）

- **状态**：Implemented & Verified（Tech Lead 评审 GO `1 / 1 / 1`，3 轮交替 A/B + 4-JVM JFR 实测 `CL_GET c=64 P=8 = 344.7K ops/s (3.98×)`、单操作 Gateway 分配 `-73.6%`，待批准 `--no-ff` 合入 `develop`）
- **日期**：2026-12-14
- **版本目标**：`v7.2.0` — Wave 11A（三波规划第一顺位：集群 RPC 与读路径现代化 + 数据正确性 Bug 修复）
- **关联决策**：[ADR-0041](ADR-0041-netty-rpc-transport.md)（Netty RPC）、[ADR-0083](ADR-0083-distributed-txn-rpc.md)（事务 RPC）、[ADR-0110](ADR-0110-rbac-gateway-rpc.md)（RBAC 守卫）、[ADR-0276](ADR-0276-typed-value-codec.md)（`TypedValueCodec`）、[ADR-0379](ADR-0379-netty-io-uring-transport.md)（`NettyTransportFactory`）、[ADR-0394](ADR-0394-cluster-hardening-2pc-parallel-and-fdatasync.md)（`BoundedVirtualKeyExecutor`）、[ADR-0398](ADR-0398-cross-region-2pc-presumed-abort-and-async-finalize.md)（Wave 10E 2PC 收官）
- **基线数据来源**：[v7.1.0 全栈 16 场景 3 轮交替 A/B 与 6-JVM JFR 报告](../benchmark/v7.1.0-fullstack-comparison-report.md)（`develop @ eb3e8606` / `41286f9a`）

---

## 1. Context & Verified Baseline（问题背景、实测基线与只读实勘约束）

### 1.1 生产级数据正确性 Bug（`TXN_GET` 三重缺陷）

在 [TransactionParticipant.java](../../tiering-cluster/src/main/java/io/tieringkv/transaction/participant/TransactionParticipant.java#L466-L472) 与 [CoordinatorStorageEngine.java](../../tiering-cluster/src/main/java/io/tieringkv/runtime/CoordinatorStorageEngine.java#L61-L67) 的集群读路径中存在 **3 项真实正确性缺陷**：

1. **非 UTF-8 二进制值静默损坏（核心数据损坏 Bug）**：
   - `TransactionParticipant.get(byte[] key)` 将 MVCC 原始 `byte[]` 包装为 `new String(value, StandardCharsets.UTF_8)` 塞入 `TxnMessages.Response(OK, message)`；
   - `TxnRpcCodec.encodeResponse` 再次 `message.getBytes(UTF_8)`；
   - `TxnRpcCodec.decodeResponse` 再次 `new String(..., UTF_8)`；
   - `CoordinatorStorageEngine.get` 再次 `response.message().getBytes(UTF_8)`。
   - **后果**：任何非合法 UTF-8 字节流（Protobuf、gzip/LZ4 压缩块、图片、随机二进制 payload，乃至本系统 `TypedValueCodec` 编码的 `HASH`/`LIST`/`ZSET`/`VECTOR` 复合类型载荷）都会在往返中被静默替换为 `U+FFFD`（`0xEF 0xBF 0xBD`），造成静默数据损坏，同时每次 `GET` 额外做 **4 次 UTF-8 转码**。
2. **空字符串 `""`（`new byte[0]`）静默退化为 `nil`（`null`）**：
   - `TransactionParticipant.get()` 用 `Status.ALREADY + ""` 表示键不存在、用 `Status.OK + ""` 表示值为空字节；
   - `CoordinatorStorageEngine.get()` 却以 `response.succeeded() && response.message() != null && !response.message().isEmpty()` 判定命中（`succeeded()` 对 `OK` 和 `ALREADY` 都返回 `true`！），导致集群模式下 `SET k ""` 后 `GET k` 返回 `nil`、`EXISTS k` 返回 `0`。
3. **`ERROR` 帧误解码**：
   - [TxnParticipantClient.java](../../tiering-cluster/src/main/java/io/tieringkv/transaction/router/TxnParticipantClient.java#L121) 直接 `TxnRpcCodec.decodeResponse(frame.payload())`，未先校验 `frame.type() == RpcMessageType.ERROR`，遇到服务端限流/认证错误帧时丢失真实错误消息甚至可能误判状态字节。

### 1.2 实测性能基线与 6-JVM JFR 归因（WSL2 原生 `ext4`，OpenJDK 25.0.5.1）

4-JVM 集群（`metadata` + `p1` + `p2` + `gateway`，真实环回 TCP）在 `v7.1.0` 下的 3 轮交替中位基线如下：

| 场景 | `v7.1.0` 3 轮 / **中位数** | P50 / P99 / P99.9 | 备注 |
| :--- | :--- | :--- | :--- |
| **`CL_GET (c=16, P=1)`** | `42,745.5 / 41,735.9 / 40,416.9` (**`41,735.9 ops/s`**) | `0.346 / 0.988 / 1.399 ms` | 对比单机 `SA_HOT_GET (c=16, P=1)` `111.9K ops/s` 仍有 `2.68×` 落差 |
| **`CL_GET (c=64, P=8)`** | `86,156.9 / 88,162.2 / 86,017.9` (**`86,156.9 ops/s`**) | `5.515 / 12.796 / 14.911 ms` | 对比单机冷读 `680K` / 热读 `1.17M`，集群读存在严重软件栈瓶颈 |
| **`CL_SET_1R (c=16)`** | `4,759.6 / 4,571.3 / 4,712.1` (**`4,712.1 ops/s`**) | `3.278 / 5.274 ms` | 回归守护场景 |
| **`CL_MSET_2PC (c=16)`** | `1,448.6 / 1,434.6 / 1,553.7` (**`1,448.6 ops/s`**) | `10.692 / 16.887 ms` | 回归守护场景 |
| **`CL_MIX50 (c=16)`** | `8,804.0 / 9,161.5 / 9,257.7` (**`9,161.5 ops/s`**) | `1.868 / 4.378 ms` | 回归守护场景 |

`B3-cl-gw.jfr`（Gateway 进程总堆分配 **`3,399.05 MB`**，GC 13 次 / `780.4 ms`，`VirtualThreadPinned = 0`）与源码逐行实勘精准锁定 **5 处叠加损耗**：

1. **内部 RPC 仍硬编码 JDK `NIO`**（[RpcClient.java:36,133](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcClient.java#L36)、[RpcServer.java:36-37,85](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcServer.java#L36-L37)）：前端 RESP 已用 `NettyTransportFactory` 跑在 Linux 原生 `Epoll` + `FlushConsolidationHandler` 上，而集群内部 4 节点间 RPC 仍使用 `NioEventLoopGroup` / `NioSocketChannel` / `NioServerSocketChannel`，且未开启 `FlushConsolidationHandler` 合并 `writev` 系统调用。
2. **`RpcClient` + `TxnParticipantClient` 冗余 Future 与全局定时器争用（`990.96 MB` = `29.2%` 分配）**：
   - `RpcClient.doCall/sendAndWait`（`735.6 MB` = `21.7%`）：每次调用即使连接已活跃也构造 `CompletableFuture.completedFuture(channel)` → `.thenCompose(...)` → `new CompletableFuture<>()` → `writeAndFlush().addListener(...)`（`DefaultChannelPromise` 占 `84.6 MB`）→ `future.orTimeout(...)`（在全局单线程 `CompletableFuture$Delayer` 中注册 `ScheduledFutureTask`）→ `future.handle(...).thenCompose(f -> f)`（哪怕所有事务 RPC 的 `idempotent() == false` 根本不会重试！）；
   - `TxnParticipantClient.callWithRetry`（`255.36 MB` = `7.5%`）：每次调用再叠一层 `.thenApply` → `.handle` → `completedFuture` → `.thenCompose`，单次 RPC 合计构造 **11 个 `CompletableFuture` + 1 个全局定时任务**。
3. **`RpcFrame` 与信封的 `18×` 字节拷贝放大（`250+ MB`）**：
   - [RpcFrame.java:9-16](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcFrame.java#L9-L16) 构造与 `payload()` 双重 `.clone()`，而 [RpcCodec.java:19-23](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcCodec.java#L19-L23) 的 `Encoder.encode()` 连续调用了 **3 次** `frame.payload()`（`length`、`length`、`writeBytes`）！叠加 `MultiRaftEndpoint.encodeEnvelope/decodeEnvelope`（每次 `groupId.getBytes(UTF_8)` + `ByteBuffer.allocate`）与 `TXN_GET` 4 次 UTF-8 转码，**一笔 `GET` 往返触发高达 18 次数组克隆/转码**。
4. **Gateway 每笔 `GET` 经由虚拟线程泊车/唤醒（`444.46 MB` = `13.1%` 分配 + `15.8%` `ForkJoinPool` CPU）**：
   - `CommandEngine.executeAsync` → `BoundedVirtualKeyExecutor` 为纯异步的非阻塞 `GET` 也创建虚拟线程、`CoordinatorStorageEngine.get()` 调用 `.join()` 挂起 `Continuation.doYield()`（`348.39 MB`）、RPC 回来后再唤醒 `ForkJoinPool`（`deactivate/runWorker/signalWork` 合计 `15.8%` CPU），并迫使同条带上的并发热键读串行排队。
5. **Gateway 默认 `maxInFlight = 256` 人为压扁 `c=64, P=8`（512 在途）流水线**：
   - [GatewayRuntime.java:132,147,203](../../tiering-cluster/src/main/java/io/tieringkv/runtime/GatewayRuntime.java#L132) 复用 `BoundedVirtualKeyExecutor.DEFAULT_MAX_INFLIGHT = 256`，导致 64 连接 × 8 流水线（512 在途请求）一半被阻塞在 `inflightPermits.acquire()` 上。

### 1.3 只读实勘发现的 7 条隐性工程约束

| # | 隐性约束 | 源码证据 | 设计硬要求 |
| :---: | :--- | :--- | :--- |
| **C1** | **EventLoop 线程同步 `Thread.sleep(10)` 隐患** | [TxnParticipantClient.java:135](../../tiering-cluster/src/main/java/io/tieringkv/transaction/router/TxnParticipantClient.java#L135) | `.handle(...)` 运行在 Netty EventLoop 线程，重试退避必须改为非阻塞 `CompletableFuture.delayedExecutor`，严禁阻塞 EventLoop。 |
| **C2** | **`RpcClient` 断连未快速失败（3s 悬挂）** | [RpcClient.java:254-267](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcClient.java#L254-L267) | `ResponseHandler` 必须实现 `channelInactive`，立即从 `channels` 摘除死连接并 fail 该连接全部在途 `pending` 请求，且配合 `pending.put` 后二次检查 `channel.isActive()`（Dekker 模式）消除竞态窗口。 |
| **C3** | **同连接流水线严格线性序 + 防写饥饿 + 全局背压** | [BoundedVirtualKeyExecutor.java](../../tiering-server/src/main/java/io/tieringkv/execution/BoundedVirtualKeyExecutor.java#L40-L185)、[BoundedVirtualKeyExecutorTest.java:103-148](../../tiering-server/src/test/java/io/tieringkv/execution/BoundedVirtualKeyExecutorTest.java#L103-L148) | Gateway 异步直通 `GET` 不仅要防止 `SET → GET` 乱序，还必须防止 `GET → SET` 乱序与 `GET1 → SET → GET2` 写饥饿；且必须计入 `inflightPermits` / `queuedTasks`，饱和时照常触发 `ERR server busy` 背压！ |
| **C4** | **单对端 1 条复用连接契约** | [RpcTest.java:126](../../tiering-cluster/src/test/java/io/tieringkv/cluster/rpc/RpcTest.java#L126)、`DistributedProductionBenchmarkTest.java:139` | 存量测试硬断言 `client.connectionCount() == 1`，默认保持每 peer 单 TCP 多路复用连接（Epoll + `FlushConsolidationHandler` 足以跑满环回/万兆）。 |
| **C5** | **`RpcServer` 绑定失败幂等清理** | [WaveD2ClusterFalsificationTest.java:20-23](../../tiering-cluster/src/test/java/io/tieringkv/cluster/WaveD2ClusterFalsificationTest.java#L20-L23) | `RpcServer.start()` 端口冲突时自动释放已创建的 EventLoopGroup，二次 `close()` 必须幂等无异常。 |
| **C6** | **RBAC 权限守卫与零停机滚动升级** | [RpcPermissionGuard.java:22](../../tiering-server/src/main/java/io/tieringkv/security/rpc/RpcPermissionGuard.java#L22)、[GatewayRbacIntegrationTest.java:111](../../tiering-server/src/test/java/io/tieringkv/security/GatewayRbacIntegrationTest.java#L111) | 保留既有 `TXN_GET(26)` / `TXN_GET_RESPONSE(27)` 语义与 RBAC `"TXN_GET" -> Permission.READ`，双向滚动升级 100% 兼容。 |
| **C7** | **模块依赖边界与零新第三方依赖** | [PackageBoundaryTest.java:71-101](../../tiering-cluster/src/test/java/io/tieringkv/architecture/PackageBoundaryTest.java#L71-L101)、[tiering-server/pom.xml:38-69](../../tiering-server/pom.xml#L38-L69) | `tiering-cluster` 已传递依赖 `tiering-server` 的 `netty-transport-native-epoll`（`linux-x86_64` / `linux-aarch_64`）；`StorageEngine` 扩展默认方法与 `CommandExecutor` 扩展默认方法完全保持有向无环依赖，**0 新第三方 JAR**，SpotBugs High **0 bugs**。 |

---

## 2. Design Options & Trade-offs（设计方案权衡与推荐决策）

### 决策点 1：`TXN_GET` 二进制安全线协议兼容方案

| 选项 | 方案说明 | 滚动升级兼容性 | RBAC / 代码复杂度 | 性能收益 |
| :---: | :--- | :--- | :--- | :--- |
| **选项 1（推荐）** | **原地复用 `TXN_GET_RESPONSE(27)` 既有字节布局 `[1B status][raw bytes]`**：服务端直接写入 `[0=OK][raw value]` / `[1=ALREADY]`，客户端 `getRaw()` 直接按 `status` 切片返回原始 `byte[]`（含 `new byte[0]` 空值）或 `null`，彻底取消 4 次 UTF-8 转码；保留旧 Java 方法 `get()` 源码兼容。 | **100% 双向无缝兼容**：对所有合法 UTF-8 值，wire 字节与 `v7.1.0` 逐比特一致；`v7.2.0 GW ↔ v7.1.0 P` 甚至立刻修复空串读！ | **最低**：无需新增 `RpcMessageType`，`RpcPermissionGuard("TXN_GET")` 零改动 | **最大**：单次 `GET` 消除 4 次 UTF-8 编解码 + `TxnMessages.Response` 对象分配 |
| 选项 2 | 新增 `TXN_GET_RAW(54)` / `TXN_GET_RAW_RESPONSE(55)` 独立消息类型 | **较差**：`v7.2.0 GW` 访问 `v7.1.0 P` 会触发 `unknown rpc type 54`，需要额外版本协商/回退 | 中等：需改 `RpcMessageType`、`RpcPermissionGuard` 与 RBAC 单测 | 相同 |

### 决策点 2：Gateway 异步直通 `GET` 的同键一致性模型

| 选项 | 方案说明 | 同键线性一致性 | 并发吞吐收益 | 风险与复杂度 |
| :---: | :--- | :--- | :--- | :--- |
| **选项 1（推荐）** | **RW-FIFO 条带协议（`StripeLane.activeAsyncReads` + `!scheduled && queue.isEmpty()`）+ `StorageEngine.getAsync(byte[])` SPI**：空闲条带多读完全并发直通 Netty EventLoop（0 虚拟线程）；写任务若见 `activeAsyncReads > 0` 则排队等待全部在途异步读完成后再启动 `drainStripe`；有写排队时新读自动退回 `submit()` 排队防写饥饿；完整计入 `inflightPermits` / `queuedTasks` 背压。 | **100% 严格保证**：`SET→GET`、`GET→SET`、`GET1→SET→GET2` 全部满足单连接流水线线性序，零写饥饿 | **最高**：消除 `444 MB` 虚拟线程分配 + `15.8%` `ForkJoinPool` CPU，热键支持多读并行 | 低（~50 行状态机，易用并发证伪测试穷尽检验） |
| 选项 2 | 仅检查 `!lane.scheduled && lane.queue.isEmpty()` 不追踪 `activeAsyncReads` | **存在缺陷**：同连接流水线 `GET k` + `SET k v2` 时 `SET` 可能抢在 `GET` RPC 之前提交导致 `GET` 错读未来值 | 与选项 1 相近 | **不可接受**（破坏单连接顺序语义） |
| 选项 3 | 维持全部 `GET` 走 `BoundedVirtualKeyExecutor` 虚拟线程，仅优化底层 RPC | 保持现状 | 中等（仍留存 `444 MB` 分配 + `15.8%` CPU + 同条带热键读串行） | 最低 |

### 决策点 3：内部 RPC 传输层、定时器、帧拷贝与 Gateway 默认在途并发上限

| 选项 | 方案说明 | 预期收益 | 兼容性与运维风险 |
| :---: | :--- | :--- | :--- |
| **选项 1（推荐）** | ① 扩展 `NettyTransportFactory.openClientTransport()`，`RpcClient`/`RpcServer` 在 Linux 自动启用 `Epoll` + `PooledByteBufAllocator` + `FlushConsolidationHandler(256, true)`（保留 `-Dtieringkv.cluster.rpc.transport=nio` 独立回退）；<br>② `RpcClient` 改为单 Future `PendingCall` + `25 ms` 周期超时清扫 + `channelInactive` 快速失败 + `voidPromise()` + 非幂等 RPC 零重试包装；<br>③ `RpcFrame` 改为 `public final class`（对外保持防御拷贝 API，包内提供 `wrapOwned`/`rawPayload` 零克隆）+ `RpcCodec.Decoder` 严格校验 `payloadLength == length - 13`；<br>④ 保持单 peer 单连接（`connectionCount() == 1`），将 `GatewayRuntime` 默认 `maxInFlight` 从 `256` 提升至 **`1024`**（与 `c=64, P=8` 512 在途匹配，仍受 `--gateway-max-inflight` / `MAX_INFLIGHT_LIMIT=4096` 严格封顶）。 | 集群 `GET (c=64, P=8)` 预期 **`2.3×–3.5×`**（冲刺 `200K–300K ops/s`），`cl-gw` 分配 **`-50%+`**，同时正面惠及 `SET_1R` / `MSET_2PC` | 低：全部带独立 Kill Switch，100% 满足既有测试契约（`connectionCount()==1`、`WaveD2` 绑定失败清理、`RpcSecurityTest`） |
| 选项 2 | 同选项 1 的 ①②③，但保守维持 `GatewayRuntime` 默认 `maxInFlight = 256` | `c=16, P=1` 同选项 1；但 `c=64, P=8`（512 在途）一半请求被迫退回虚拟线程队列，吞吐少吃 ~35% | 极低 |

### 2.4 Tech Lead 评审拍板与 3 条实现红线

- **最终决策**：**`1 / 1 / 1`**（`TXN_GET_RESPONSE(27)` 原地二进制安全复用 / `BoundedVirtualKeyExecutor` RW-FIFO 异步直通 `GET` / `NettyTransportFactory` 客户端 `Epoll` + 单 Future `PendingCall` + 25ms 清扫 + `channelInactive` 快败 + `voidPromise()` + 零克隆 `RpcFrame` + Gateway 默认 `maxInFlight = 1024`）。
- **实现红线 ①（`activeAsyncReads` 与 `inflightPermits` 异常安全零泄漏）**：`StorageEngine.getAsync()` 同步抛异常或返回异常/超时/断连 Future 时，必须在 `try/catch` + `whenComplete` 中**严格恰好一次**递减 `activeAsyncReads`、释放 `inflightPermits`，并在 `activeAsyncReads == 0` 且队列非空时立即唤醒等待的写任务。
- **实现红线 ②（`voidPromise()` + `exceptionCaught` + `channelInactive` 快败闭环）**：`voidPromise()` 写失败触发 `exceptionCaught` 主动关闭损坏连接，`channelInactive` 立刻快败该连接全部 `pending` 调用（不悬挂至 3s 超时），证伪测试覆盖对端中途强杀验证快速失败与 `pending` 归零。
- **实现红线 ③（三重 Bug 专项证伪测试必覆盖）**：覆盖空串 `""` vs `nil`（`GET` / `EXISTS`）、非 UTF-8 原始字节（`0x00, 0x80, 0xFE, 0xFF` 及 `TypedValueCodec` 复合载荷）逐字节无损、`RpcMessageType.ERROR` 精准拦截与非阻塞重试（绝不在 Netty EventLoop 上休眠）。

---

## 3. Detailed Design & Wire/Concurrency Model（详细设计）

### 3.1 `NettyTransportFactory` 客户端传输扩展与 `RpcClient` / `RpcServer` Epoll 升级

- **文件**：[NettyTransportFactory.java](../../tiering-server/src/main/java/io/tieringkv/network/tcp/NettyTransportFactory.java)、[RpcClient.java](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcClient.java)、[RpcServer.java](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcServer.java)
- **扩展 API**：
  - 在 `NettyTransportFactory` 新增 `public record ClientTransport(TransportResolution resolution, EventLoopGroup workerGroup, Class<? extends SocketChannel> channelClass)` 及 `openClientTransport(int workerThreads)`，以及支持指定覆盖模式的 `openServerTransport(int bossThreads, int workerThreads, String modeOverride)` / `openClientTransport(int workerThreads, String modeOverride)`。
  - `TransportSupport` 增加 `ioUringClientChannelClass()`（`IOUringSocketChannel.class`）、`epollClientChannelClass()`（`EpollSocketChannel.class`）、`nioClientChannelClass()`（`NioSocketChannel.class`），严格复用已有两级运行期安全降级（`io_uring -> epoll -> nio`）与单次 WARN 去重机制。
  - 默认 `auto` 保守遵循 `epoll -> nio`，**永不隐式启用 `io_uring`**（遵守 ADR-0379）。
- **`RpcServer` 现代化**：
  - 将 `boss` / `worker` 延迟至 `start()` 中通过 `NettyTransportFactory.openServerTransport(1, 0, rpcTransportOverride())` 创建；`start()` 异常分支和幂等 `close()` 均安全判空关闭并置空，100% 满足 `WaveD2ClusterFalsificationTest`。
  - `ServerBootstrap` 补齐 `SO_BACKLOG = 4096`、`ALLOCATOR = PooledByteBufAllocator.DEFAULT`、`childOption(SO_KEEPALIVE, true)`、`childOption(WRITE_BUFFER_WATER_MARK, 64KiB/512KiB)`；Pipeline 头部接入 `FlushConsolidationHandler(256, true)`。
  - `RpcServer.Handler.channelRead0` 优化：若 `asyncHandler` 返回的 `CompletableFuture` 已就绪（`isDone()`，如 `TXN_GET`、`TXN_PREWRITE`、`APPEND_ENTRIES`），直接零分配 `ctx.writeAndFlush(frame, ctx.voidPromise())`，跳过 `.whenComplete(...)` Lambda 包装！
- **`RpcClient` 现代化**：
  - 构造器通过 `NettyTransportFactory.openClientTransport(0, rpcTransportOverride())` 初始化 `EventLoopGroup` 与 `channelClass`，`Bootstrap` 补齐 `TCP_NODELAY = true`、`SO_KEEPALIVE = true`、`ALLOCATOR = PooledByteBufAllocator.DEFAULT`、`WRITE_BUFFER_WATER_MARK`，Pipeline 头部接入 `FlushConsolidationHandler(256, true)`（位于 `ssl`/`decoder`/`encoder`/`handler`/`authSender`/`connect` 之前）。
  - **单 Future `PendingCall` + 25ms 周期超时清扫 + Dekker 断连快速失败**：
    ```java
    private static final class PendingCall extends CompletableFuture<RpcFrame> {
        final Channel channel;
        final long deadlineNanos;
        final long timeoutMillis;
        PendingCall(Channel channel, long deadlineNanos, long timeoutMillis) { ... }
    }
    ```
    1. **活跃连接快路径**：`Channel ch = channels.get(address); if (ch != null && ch.isActive())` 直接调 `sendOnChannel(...)`，彻底绕开 `CompletableFuture.completedFuture(channel).thenCompose(...)`。
    2. **注册 + Dekker 断连校验 + `voidPromise()`**：
       ```java
       PendingCall call = new PendingCall(channel, System.nanoTime() + timeoutNanos, timeoutMillis);
       pending.put(frame.requestId(), call);
       if (!channel.isActive()) {
           if (pending.remove(frame.requestId(), call)) {
               call.completeExceptionally(new ClosedChannelException());
           }
           return call;
       }
       channel.writeAndFlush(frame, channel.voidPromise());
       ```
       若 `writeAndFlush` 遇底层 I/O 错误，Netty 通过 `voidPromise` 触发 `ResponseHandler.exceptionCaught` → `ctx.close()` → `ResponseHandler.channelInactive`，遍历 `pending` 立即以 `ClosedChannelException` 失败所有关联该 `channel` 的在途请求并 `channels.remove(address, channel)`。
    3. **周期超时清扫**：在 `group.next()` 注册单个 `scheduleAtFixedRate(this::sweepTimeouts, 25, 25, TimeUnit.MILLISECONDS)`，空表 O(1) 返回；超时条目以 `TimeoutException` 原子移除并失败。`close()` 时取消定时任务、以 `ClosedChannelException` 失败全部残留 `pending`、有界等待关闭 channels（`<= 5s`）并优雅关闭 `group`。
    4. **非幂等 RPC 零重试包装**：当 `retries <= 0 || !frame.type().idempotent()` 时直接返回 `call`（**整条 `RpcClient.call()` 仅分配 1 个 `CompletableFuture`**）；仅对 Raft 幂等 RPC 且 `retries > 0` 挂接单层重试回调。

### 3.2 `RpcFrame` 零克隆内部通路、`RpcCodec` Fail-Closed 与 `MultiRaftEndpoint` 优化

- **`RpcFrame`**（[RpcFrame.java](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcFrame.java)）：
  - 由 `record` 演进为 `public final class RpcFrame`（完整保留 `new RpcFrame(long, RpcMessageType, byte[])`、`requestId()`、`type()`、`payload()`、`equals`/`hashCode`/`toString` 公共契约与防御拷贝）；
  - 新增包内静态工厂 `static RpcFrame wrapOwned(long requestId, RpcMessageType type, byte[] ownedPayload)` 与包内只读访问 `byte[] rawPayload()`、`int payloadLength()`；
  - 另提供只读视图访问 `public int payloadLength()` 与 `public byte[] copyPayloadRange(int from, int to)`（供 `TxnParticipantClient.getRaw()` 直接切片提取 `[1..N)`，避免先全量 clone 再 `Arrays.copyOfRange`）。
- **`RpcCodec`**（[RpcCodec.java](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/RpcCodec.java)）：
  - `Encoder.encode` 直接读 `byte[] raw = frame.rawPayload()` 一次写入 `13 + raw.length`、`requestId`、`type`、`raw.length`、`raw`（从 **3 次 clone 降为 0 次 clone**）；
  - `Decoder.decode` 增加严格 Fail-Closed 长度一致性检查：`if (payloadLength != length - 13) throw new IllegalArgumentException("payload length mismatch: " + payloadLength + " != " + (length - 13));`，并以 `RpcFrame.wrapOwned(requestId, type, payload)` 封装（从 **2 次分配降为 1 次**）。
- **`MultiRaftEndpoint`**（[MultiRaftEndpoint.java](../../tiering-cluster/src/main/java/io/tieringkv/cluster/rpc/MultiRaftEndpoint.java)）：
  - 增加 `ConcurrentHashMap<String, byte[]> encodedGroupIds` 缓存 `groupId.getBytes(UTF_8)`，并用 `byte[]` 直接偏移写入替代 `ByteBuffer.allocate`；
  - 接收端 `decodeEnvelope(byte[] raw)` 直接操作 `frame.rawPayload()`（跳过 clone），用无 `ByteBuffer` 的偏移解码 + `new String(raw, 4, len, UTF_8)` 读取 `groupId`，使用 `wrapOwned` 封装响应帧；
  - 对非阻塞 RPC（如 `TXN_GET`、`TXN_PREWRITE`）在 `RpcServer` 中支持直调同步快速返回（或已完成的 `completedFuture` 配合 `RpcServer.isDone()` 快路径），消除无效 `UniCompletion` 分配。

### 3.3 `TXN_GET` 二进制安全线格式与 `TxnParticipantClient` 非阻塞重试

- **线协议格式（100% 向前兼容 `TXN_GET_RESPONSE(27)`）**：
  ```text
  TXN_GET_RESPONSE (wireValue = 27) payload:
  +-------------------+----------------------------------------+
  | status (1 byte)   | body (0..N bytes)                      |
  +-------------------+----------------------------------------+
  | 0 = OK            | raw value bytes (0 bytes = empty "")   |
  | 1 = ALREADY       | empty (key not found -> null / nil)    |
  | 3 = ERROR         | UTF-8 error message                    |
  +-------------------+----------------------------------------+
  ```
- **服务端**：
  - `TransactionParticipant` 新增 `public byte[] getRaw(byte[] key) { return engine.latestValue(key); }`（保留 `get(byte[] key)` 兼容旧调用）；
  - `TxnParticipantRpcHandler.handle()` 对 `TXN_GET` 调用 `participant.getRaw(payload)` 并调用 `TxnRpcCodec.encodeRawGetResponse(byte[] value)`：
    - `value == null` → 复用静态常量 `RAW_GET_NOT_FOUND = new byte[]{(byte) TxnMessages.Status.ALREADY.ordinal()}`（**0 字节分配**！）；
    - `value != null` → `byte[] out = new byte[1 + value.length]; out[0] = (byte) Status.OK.ordinal(); System.arraycopy(value, 0, out, 1, value.length);`（0 UTF-8 转码，完美保留任意 `0x00..0xFF` 与 `new byte[0]`）。
- **客户端**：
  - `TxnParticipantClient` 新增 `public CompletableFuture<byte[]> getRaw(byte[] key)`（`RegionTxnClient` 同步透传 `getRaw(byte[] key)`）：
    - 取消 `key.clone()`（底层仅读）；
    - 重写 `callWithRetry` / `callRawWithRetry` 为 **单 `CompletableFuture` 结果对象**（消除 `.thenApply` + `.handle` + `completedFuture` + `.thenCompose` 4 层包装）；
    - 显式校验 `frame.type() == RpcMessageType.ERROR` 并以 `IllegalStateException` Fail-Closed；
    - 遇可重试 `IllegalStateException` 时使用 `CompletableFuture.delayedExecutor(RETRY_DELAY_MILLIS, TimeUnit.MILLISECONDS)` 异步调度重试，**彻底消除 Netty EventLoop 上的 `Thread.sleep(10)` 阻塞**！
    - 解码 `TXN_GET_RESPONSE`：`status == OK` 直接 `frame.copyPayloadRange(1, len)`（`len == 1` 返回共享 `EMPTY_BYTES`）；`status == ALREADY` 返回 `null`；其余状态抛 `IllegalStateException`。
  - `CoordinatorStorageEngine`：
    - `get(byte[] key)` 改调 `coordinator.regionFor(key).getRaw(key).join()`（同步路径同样立即获得二进制安全与空串修复）；
    - 实现 `supportsAsyncGet()`（依据开关返回 `true`）与 `getAsync(byte[] key)` 直接返回 `coordinator.regionFor(key).getRaw(key)`！

### 3.4 Gateway 无冲突异步 `GET` 直通（RW-FIFO 条带协议）

- **`StorageEngine` SPI**（[StorageEngine.java](../../tiering-storage/src/main/java/io/tieringkv/storage/StorageEngine.java)）：
  - 新增两个向后兼容 `default` 方法：
    - `default boolean supportsAsyncGet() { return false; }`
    - `default CompletableFuture<byte[]> getAsync(byte[] key) { return CompletableFuture.completedFuture(get(key)); }`
  - 单机 `MemTable` / `TieringStorageEngine` 无需实现（保持原状返回 `false`），仅 `CoordinatorStorageEngine` 覆写。
- **`CommandExecutor` & `BoundedVirtualKeyExecutor` RW-FIFO 条带状态机**（[BoundedVirtualKeyExecutor.java](../../tiering-server/src/main/java/io/tieringkv/execution/BoundedVirtualKeyExecutor.java)）：
  - `CommandExecutor` 新增默认方法：
    - `default int tryAcquireAsyncRead(byte[] key) { return -1; }`
    - `default void releaseAsyncRead(int stripe) {}`
  - `BoundedVirtualKeyExecutor.StripeLane` 新增 `int activeAsyncReads`（在既有 `lane.lock` 内保护，0 额外锁、0 载体钉死）：
    1. **`tryAcquireAsyncRead(byte[] key)`**：
       - 若 `closed.get()` 返回 `-1`；
       - 预占 `queuedTasks`（超 `maxQueued` 则回退 `-1`，后续走 `submit()` 返回 `ERR server busy`）并尝试非阻塞 `inflightPermits.tryAcquire()`（失败则回退 `-1`，后续走 `submit()` 排队等待许可）；
       - 持 `lane.lock` 检查 `!closed.get() && !lane.scheduled && lane.queue.isEmpty()`：
         - **成立**：`lane.activeAsyncReads++`，`activeTasks.incrementAndGet()`，返回 `stripe >= 0`；
         - **不成立**（条带上有在途或排队任务）：释放 permit 与 `queuedTasks`，返回 `-1`，调用方无缝回落 `submit()` 排在写任务之后。
    2. **`submit(byte[] key, Runnable task)` 改动**：
       - 在 `lane.lock` 内将 `if (!lane.scheduled)` 改为 **`if (!lane.scheduled && lane.activeAsyncReads == 0)`**；
       - 若当前有异步读在途（`activeAsyncReads > 0`），任务安全留在 `lane.queue` 尾部暂不启动 `drainStripe`；且因 `!lane.queue.isEmpty()`，任何后续新 `GET` 均无法插队（**零写饥饿**）。
    3. **`releaseAsyncRead(int stripe)`**：
       - `activeTasks.decrementAndGet()`、`inflightPermits.release()`、`queuedTasks.decrementAndGet()`；
       - 持 `lane.lock`：`lane.activeAsyncReads--`；若 `lane.activeAsyncReads == 0 && !lane.scheduled && !lane.queue.isEmpty() && !closed.get()`，置 `lane.scheduled = true` 并调度 `virtualExecutor.execute(() -> drainStripe(lane))`。
- **`CommandEngine.executeAsync(RespCommand, BiConsumer)` 异步直通分支**（[CommandEngine.java](../../tiering-server/src/main/java/io/tieringkv/command/CommandEngine.java#L204-L251)）：
  - 仅当 `standardGet && storage.supportsAsyncGet() && (captured == null || !captured.inMulti()) && isGetWithSingleArg(command)` 时进入；
  - 同步在当前调用栈完成 ACL 校验（`checkAccess(command)`，拒绝直接回调 `RespError`）；
  - 尝试 `int stripe = executor.tryAcquireAsyncRead(key)`：
    - 若 `stripe < 0`，回落原有 `executor.submit(key, ...)`（完全保持原队列/背压/FIFO 行为）；
    - 若 `stripe >= 0`：记录 `startNanos`（当 `slowLog != null`），调用 `storage.getAsync(key)`（`try/catch` 防同步抛异常泄漏 permit），并在 `whenComplete((value, error) -> ...)` 中：
      1. 立即 `executor.releaseAsyncRead(stripe)`（第一时间释放写等待与许可）；
      2. 若 `slowLog != null`，记录耗时；
      3. 若 `error != null`，`callback.accept(null, error)`；否则按 `GetCommand` 相同语义转换（`null -> RespNull.BULK_STRING`、`TypedValueCodec.typeOf(value) != STRING -> TypeSupport.wrongType()`、其余 `new RespBulkString(value)`）并回调 `callback.accept(resp, null)`。
  - **并发顺序与响应保序**：`CommandHandler` 的 `ResponseSequencer` 仍在客户端 EventLoop 按 `sequence` 严格保序回写，`CommandHandler` 零需修改！
- **`GatewayRuntime` 默认 `maxInFlight` 提升**：
  - 将 `GatewayRuntime` 默认并发许可由 `256` 提升至 `1024`（仍支持 `--gateway-max-inflight` / `TIERING_GATEWAY_MAX_INFLIGHT` 覆盖，上界 `MAX_INFLIGHT_LIMIT = 4096`），让 `c=64, P=8`（512 在途）全程停留在无阻塞异步直通路径。

### 3.5 Round 2 JFR 闭环调优定稿补充（`a7144871`）

经 Round 1 JFR 归因与并发证伪验证，最终落地代码同步包含以下 4 项定稿增强：
1. **`BoundedVirtualKeyExecutor.drainStripe` ABA 竞态修复（`b8654011`）**：引入栈局部 `handedOff` 权柄标记，禁止正常退出解锁后在 `finally` 中二次覆盖 `lane.scheduled = false`，消除极窄窗口下新进写任务被异步读越过的风险。
2. **全链路零 `CompletableFuture` 回调热路径**：`StorageEngine.getAsync(key, cb)` → `CoordinatorStorageEngine` → `RegionTxnClient.getRawAsync` → `TxnParticipantClient.getRawAsync` → `RpcTxnTransport.callAsync` → `MultiRaftEndpoint.callTxnAsync` → `RpcClient.callAsync`；`CommandEngine` 以单个内置 `AtomicIntegerFieldUpdater` 的 `AsyncGetCallback` 替代 `CompletableFuture` + `AtomicBoolean` + Lambda，守住红线 ① 严格恰好释放一次。
3. **零拷贝信封前缀与免 `String` 路由**：`RpcFrame.wrapOwnedWithPrefix` 由 `RpcCodec.Encoder` 直接顺序写出缓存的 `[4B idLen][groupId UTF-8]` 前缀与原始 `key` 载荷；接收端 `MultiRaftEndpoint.resolveGroupId` 优先匹配已注册组 UTF-8 字节表免除每请求 `new String`。
4. **零分配出站合并刷写器与有界 RPC 线程**：`RpcClient` 以单 EventLoop 零分配 `CoalescingFlushHandler`（缓存单 `Runnable` + `ctx.executor().execute`，免除 `FlushConsolidationHandler.submit()` 的每批 `PromiseTask` 分配）兼顾 `c=64 P=8` `writev` 聚合与 `c=16 P=1` 低延迟；`CommandHandler` `ResponseBatcher` 改用 `ctx.voidPromise()`；`RpcClient`/`RpcServer` 工作线程收口至 `clamp(cores, 2, 8)`。

---

## 4. Kill Switch & Rollback Plan（紧急回退开关与优先级）

所有优化均提供独立无损回退开关，严格遵循统一优先级 **`显式编程构造参数 > CLI 参数 > JVM -D 系统属性 > 环境变量 > 默认值`**：

| 开关项 | CLI / 构造 | JVM `-D` 属性 | 环境变量 | 默认值 | 回退行为 |
| :--- | :--- | :--- | :--- | :---: | :--- |
| **集群内部 RPC 传输层** | — | `-Dtieringkv.cluster.rpc.transport=nio`（缺省继承 `-Dtieringkv.transport`） | `TIERING_CLUSTER_RPC_TRANSPORT=nio` | `auto`（Linux=`epoll`，非 Linux=`nio`） | 立刻切回 JDK `NIO` 传输（不影响前端 RESP 传输层） |
| **Gateway 异步直通 `GET`** | `--gateway-async-get=false` | `-Dtieringkv.gateway.async-get=false` | `TIERING_GATEWAY_ASYNC_GET=false` | `true` | `CoordinatorStorageEngine.supportsAsyncGet()` 返回 `false`，全部 `GET` 无缝退回 `BoundedVirtualKeyExecutor` 虚拟线程路径（`TXN_GET` 二进制安全修复依然生效） |
| **Gateway 最大在途许可** | `--gateway-max-inflight=256` | `-Dtieringkv.gateway.max-inflight=256` | `TIERING_GATEWAY_MAX_INFLIGHT=256` | `1024` | 恢复 `v7.1.0` 256 在途上限 |

> **安全回退说明**：`TXN_GET` 二进制安全修复本身是纯 Bug 修复且 100% 线协议向前兼容，不需要退回损坏数据的旧行为。

---

## 5. Falsification Test Plan（专项证伪测试计划）

新增专项测试套件 `Wave11AClusterRpcAndAsyncGetTest`（`tiering-cluster`）与 `NettyTransportFactoryTest` / `BoundedVirtualKeyExecutorTest` 补充用例，专门构造极端边界试图击穿实现：

1. **二进制值与复合类型零损坏证伪**：
   - 通过真实 4-JVM（或同进程多端口 TCP）`Gateway → Coordinator → Participant` 端到端写入并读取：
     - 包含全部 256 个字节值 `0x00..0xFF` 的随机二进制数组；
     - 典型非法 UTF-8 序列（`0x80`, `0xFF`, `0xC0 0xAF`, 截断 3 字节序列 `0xE4 0xB8`）；
     - `128 KiB` 大二进制值（验证大帧完整往返无截断）；
     - 空字符串 `""`（`new byte[0]`）与不存在键 `nil` 的精确区分（`SET empty ""` → `GET empty` 返回 `""` 而非 `nil`、`EXISTS empty` 返回 `1`）；
     - 复合类型（`HSET`/`LPUSH`/`ZADD` 含二进制编码载荷）经集群 `CoordinatorStorageEngine` 读写并验证 `GET` 正确返回 `WRONGTYPE`。
2. **RW-FIFO 异步读线性序与零写饥饿证伪**：
   - **测试 A（`SET → GET` FIFO）**：单连接高深度流水线反复交错 `SET k v_i` + `GET k`（64 并发客户端 × 500 轮），断言每次 `GET k` 严格观测到不早于紧前 `SET k v_i` 的值；
   - **测试 B（`GET → SET` 顺序与防重排）**：使用受控延迟 `AsyncReadableStorageEngine` 钩住 `GET1`（不立即完成），随后提交 `SET k v2` 与 `GET2`：断言在 `GET1` 完成前 `SET` **绝对不会开始执行**，且 `GET2` 绝不插队至 `SET` 之前；`GET1` 完成后严格按 `GET1 → SET → GET2` 顺序执行；
   - **测试 C（异步异常不泄漏许可）**：`getAsync` 同步抛异常与返回 failed future 两种场景各执行 1,000 次，断言 `activeCount() == 0`、`queuedCount() == 0` 且后续 `SET` 正常推进；
   - **测试 D（全局背压不失效）**：复用饱和队列场景验证 `maxQueued` 打满时异步 `GET` 仍准确返回 `ERR server busy`。
3. **`RpcClient` / `RpcServer` Epoll、断连快败、超时清扫与畸形帧防护证伪**：
   - Linux 环境验证 `RpcClient` 与 `RpcServer` 默认激活 `epoll`，设置 `-Dtieringkv.cluster.rpc.transport=nio` 时严格切回 `nio`；
   - **断连快败**：服务端在请求处理期间被强杀关闭，客户端挂起 `30s` 超时的 100 个在途 RPC 必须在 **`< 500 ms`** 内全部以异常失败，且 `pending` 活跃计数归零、重启服务端后自动重连恢复；
   - **超时清扫**：黑洞服务端不回包，200 个 `100 ms` 超时请求全部在 `< 500 ms` 内超时失败且 `pending` 精确归零（零内存泄漏）；
   - **非阻塞重试**：`TxnParticipantClient` 遇到 `IllegalStateException` 重试 2 次期间，同连接上其他请求不被 `Thread.sleep` 阻塞（校验重试调度不在 Netty EventLoop 同步 sleep）；
   - **`RpcCodec.Decoder` Fail-Closed**：注入 `payloadLength != length - 13` 的畸形帧，断言直接抛 `IllegalArgumentException` 而非 `IndexOutOfBoundsException`；
   - **`ERROR` 帧识别**：服务端返回 `RpcMessageType.ERROR` 时 `getRaw()` 明确失败抛出含原始错误信息的异常，绝不误判为 `OK` 或 `null`。
4. **Kill Switch 证伪**：
   - `--gateway-async-get=false` / `-Dtieringkv.gateway.async-get=false` / `TIERING_GATEWAY_ASYNC_GET=false` 优先级与生效验证。
5. **虚拟线程零钉死 & 存量全量回归**：
   - JFR 核验 `jdk.VirtualThreadPinned (>= 20 ms) == 0`，`tiering-server` + `tiering-cluster` 全量单测 + `SpotBugs High = 0`。

---

## 6. Quantified Go/No-Go Gate & Validation Commands（量化验收门禁）

### 6.1 性能与健康度 Go/No-Go 门禁（WSL2 原生 `ext4`，3 轮交替 A/B：`A = develop @ 41286f9a` vs `B = Wave 11A`）

| 指标 | 基线（`v7.1.0`） | Wave 11A Go/No-Go 硬门禁 | 备注 |
| :--- | :--- | :--- | :--- |
| **`CL_GET (c=64, P=8)` 吞吐** | `86,157 ops/s` | **`>= 200,000 ops/s`（`>= 2.3×`）** | 冲刺目标 `220K–300K ops/s` |
| **`CL_GET (c=64, P=8)` P50 / P99** | `5.515 / 12.796 ms` | **P50 `<= 2.5 ms`，P99 `<= 6.0 ms`** | `-55%+` 延迟下降 |
| **`CL_GET (c=16, P=1)` 吞吐** | `41,736 ops/s` | **`>= 80,000 ops/s`（`>= 1.9×`）** | 低延迟同步压测加速 |
| **`CL_SET_1R (c=16)` / `CL_MSET_2PC (c=16)`** | `4,712 / 1,449 ops/s` | **零回退（`>= 0%`，预期正收益 `+5%–15%`）** | 强持久 1PC/2PC 回归守护 |
| **Gateway (`cl-gw`) JFR 堆分配** | `3,399 MB` | **相对同轮 A 下降 `>= 45%`** | 消除冗余 Future + VT 泊车 + 帧拷贝 |
| **正确性与运行时安全** | `err=0`, `Pinned=0` | **`errors = 0`，`log_errors = 0`，`VirtualThreadPinned = 0`，`SpotBugs High = 0`** | 含二进制/空串/断连/线性序专项证伪全绿 |

### 6.2 本地 WSL2 与远端 CI 验证命令

```bash
# 1. 本地 WSL2 模块编译、单测与 SpotBugs High 检查（tiering-storage + tiering-server + tiering-cluster）
mvn -B -pl tiering-storage,tiering-server,tiering-cluster -am \
  -Dsurefire.excludedGroups=benchmark test spotbugs:check

# 2. 遵循 wsl-ab-jfr-bench 技能在 WSL2 原生 ext4（/var/tmp/tkv-wave11a-ab）执行 3 轮交替 A/B + JDK 25 JFR
#    A = develop @ 41286f9a，B = feat/v7.2-wave11a-rpc-epoll-binary-get-async-read
#    覆盖：CL_GET(c=16,P=1)、CL_GET(c=64,P=8)、CL_SET_1R(c=16)、CL_MSET_2PC(c=16)、CL_MIX50(c=16)

# 3. 合并 develop 后盯守远端 Linux CI 26/26 全绿
#    重点核验：kernel-coverage-gate、spotbugs-high、security-scan、
#    jepsen-e2e、block-device-chaos、helm-cluster-pitr-kind-e2e、docker-compose-s3-e2e
```
