# ADR-0401: Wave 11C — 单机 RESP2 零分配 FastCommand 直解管线与冷读 Block 零拷贝直写

- **状态**：Accepted（Tech Lead 拍板 `1 / 1 / 1` + 3 条实现红线，已完成 WSL2 3 轮交替 A/B 与 JDK 25 JFR 验收，详见 [v7.2.0-wave11c-report.md](../benchmark/v7.2.0-wave11c-report.md)）
- **日期**：2026-12-14
- **版本目标**：`v7.2.0` Wave 11C（`v7.2.0` 压轴性能收官波）
- **基线提交**：`develop @ a16ee67de38cbfde416b512184c8544fa50dad99`（Wave 11A + Wave 11B 已合入且远端 Linux CI 26/26 全绿）
- **关联决策**：
  - [ADR-0006](ADR-0006-resp-protocol.md)（RESP2/RESP3 封闭类型与编解码边界）
  - [ADR-0023](ADR-0023-key-shard-executor.md) / [ADR-0032](ADR-0032-adaptive-response-batcher.md) / [ADR-0033](ADR-0033-response-buffer-and-callback-async.md)（KeyShardExecutor / ResponseSequencer / ResponseBatcher）
  - [ADR-0346](ADR-0346-module-boundaries.md)（多模块包边界：`tiering-protocol` 零内部依赖、`tiering-storage` 不依赖 `command`/`network`）
  - [ADR-0396](ADR-0396-heavykeeper-lockfree-hotcache-offheap-pool-and-zero-copy.md)（Wave 10C 堆外池与无锁热缓存）
  - [ADR-0397](ADR-0397-blocked-bloom-footer-v2-block-v2-lz4-and-blockcache-rwlock.md)（Wave 10D Block v2 + 16 分条悲观 `StampedLock` `BlockCache` + `P0-10` 零堆外 UAF）
  - [ADR-0399](ADR-0399-cluster-rpc-epoll-binary-get-and-async-gateway-read.md)（Wave 11A Gateway 复用 `TieringKvServer`/`ConnectionInitializer` 与 `RespDecoder`）

---

## 1. Context & Verified Baseline（上下文与实测基线）

### 1.1 已验证性能基线与 JFR 热点实锤

依据 [v7.1.0 全栈同机 16 场景 A/B 与 6-JVM JFR 报告](../benchmark/v7.1.0-fullstack-comparison-report.md)（WSL2 Linux `ext4`、JDK 25 + ZGC、3 轮交替中位数）：

| 维度 | 场景 | `v7.1.0` 实测基线（3 轮中位数） | 默认 ZGC P0 复验（`f0812b25`） | JFR 实锤瓶颈归因 |
| :--- | :--- | :--- | :--- | :--- |
| 单机热层 | `SA_HOT_GET (c=64, P=16)` | `1,165.7K ops/s` | `1,112.8K ops/s`（P50 `0.771 ms`） | **`B3-sa-hot.jfr` 总分配 `9.02 GB`**：存储与热键层已退出前 8，`RespDecoder` / `RespArray` / `RespRequestParser` / `RespCommand` / `CommandHandler` 四层包装吞掉 **`74.9%`（`6.75 GB`）** |
| 单机热层 | `SA_HOT_MIX50 (c=64, P=16)` | `843.4K ops/s`（唯一相对 `v7.0.2` 回退 `-12.0%`） | `888.4K ops/s`（`errors=0`） | 混合读写高频小包被协议层+派发层分配风暴与 GC 抖动拖累 |
| 单机热层 | `SA_HOT_GET (c=16, P=1)` | `111.9K ops/s` | `105.7K ops/s`（P99 `0.342 ms`） | 单跳 RTT 下协议/回调/任务包装 CPU 与分配占比高 |
| 单机热层 | `SA_HOT_SET (c=16, P=1)` | `91.7K ops/s` | `100.9K ops/s`（P50 `0.144 ms`） | 同上 |
| 单机冷层 | `SA_COLD_GET_ZIPF (c=64, P=8)` | `680.4K ops/s`（总分配 `6.33 GB`） | — | 除同等 RESP2 协议分配外，**`Block.decodeEntryTailForFind` 单独占 `20.9%`**（每次冷命中克隆 `targetKey`、解码无用元时间戳、分配 `KeyValueEntry` + `value[]` + `RespBulkString` 再二次拷贝入 `ByteBuf`） |
| 单机冷层 | `SA_COLD_GET_ZIPF (c=64, P=1)` | `297.8K ops/s` | — | 同上 |
| 单机冷层 | `SA_COLD_GET_ZIPF (c=16, P=1)` | `107.2K ops/s` | — | 同上 |
| 单机冷层 | `SA_COLD_MISS (c=16, P=1)` | `117.7K ops/s` | — | 协议层分配为主 |
| 集群网关（附带收益） | `CL_GET (c=64, P=8)` | `344.7K ops/s`（Wave 11A） | — | `GatewayRuntime` 复用 `TieringKvServer` → `ConnectionInitializer` → `RespDecoder` / `CommandHandler`；`cl-gw` 中 RESP2 协议解析仍占 **`~28.3%`** 分配 |

### 1.2 代码库只读实勘与逐层分配剖析

#### (A) RESP2 解析与派发链路（每条单机 `GET` 分配 ~16–18 个对象，每条 `SET` 分配 ~18–20 个对象）

1. **`RespDecoder.parseArray`（[RespDecoder.java:97-114](../../tiering-protocol/src/main/java/io/tieringkv/protocol/RespDecoder.java#L97-L114)）**：
   - 每条命令分配 `ArrayList<RespValue>` + 底层 `Object[]`；
   - 为命令名（`"GET"`/`"SET"`/`"DEL"`/`"MSET"`）分配 `new byte[3|4]` + `new RespBulkString`（随即丢弃）；
   - 为每个参数分配 `new RespBulkString(data)`；
   - `new RespArray(values)`（[RespArray.java:8-10](../../tiering-protocol/src/main/java/io/tieringkv/protocol/RespArray.java#L8-L10)）调用 `List.copyOf(values)` 再次分配不可变集合。
2. **`RespRequestParser.parse`（[RespRequestParser.java:24-52](../../tiering-server/src/main/java/io/tieringkv/command/RespRequestParser.java#L24-L52)）**：
   - 再次分配 `ArrayList<byte[]>` + 底层 `Object[]`，随后 `new RespCommand(nameLower, args)` 调用 `List.copyOf(args)` 第三次复制参数表。
3. **`CommandHandler` 派发与完成回调（[CommandHandler.java:251-316](../../tiering-server/src/main/java/io/tieringkv/network/connection/CommandHandler.java#L251-L316)）**：
   - `dispatchCommand` 每请求分配 1 个捕获型回调 Lambda `(response, error) -> ...`；
   - 跨线程回 EventLoop 时 `ctx.executor().execute(() -> complete(...))` 再分配 1 个捕获型 `Runnable`；
   - `complete()` 中即使 `error == null` 也每请求执行 `new Outcome(response, false)`（第 299 行），且 `sequencer.complete(..., ready -> batcher.offer(ready, false))`（第 305 行）每次传递 Lambda。
4. **`CommandEngine` 分片执行（[CommandEngine.java:211-265](../../tiering-server/src/main/java/io/tieringkv/command/CommandEngine.java#L211-L265)）**：
   - `GET` 每请求分配 1 个捕获型 `Runnable` + `KeyShardExecutor.TrackedTask`；进入 `execute()` 后还执行 `aclPolicy.authorize()`（`List.of(key)` / `toLowerCase`）、`registry.find("get")`、`GetCommand.execute()`、`new RespBulkString(value)`；
   - `SET`/`DEL` 经 `tryParseBatchableWrite` 分配 `WriteOp` + `BatchWriteCommandTask` + `TrackedBatchTask`；
   - 生产环境 [Main.java:267-289](../../tiering-server/src/main/java/io/tieringkv/Main.java#L267-L289) 默认恒传入非空 `AclPolicy` 与 `SlowLog(10_000L, 128)`，FastPath 必须原生支持零 `List<byte[]>` 的 ACL 与 SlowLog 校验。

#### (B) 冷读 `Block` 到响应缓冲链路（[Block.java:648-739](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/Block.java#L648-L739) / [Block.java:874-989](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/Block.java#L874-L989)）

1. **单机完整存储装饰器链（[Main.java:183-210](../../tiering-server/src/main/java/io/tieringkv/Main.java#L183-L210)）**：
   ```
   CommandEngine
     └─ TieringStorageEngine（写背压；get 透传）
          └─ VectorIndexSyncStorageEngine（向量写同步；get 透传）
               └─ TieringReadStorageEngine（先热层 delegate.get，若 null 且 !hasTombstone 查冷层 cold）
                    ├─ [热层] TrackingStorageEngine → HotKeyStorageEngine → WALStorageEngine → MemTable
                    └─ [冷层] ColdStorageEngine → BlockCache(16分条悲观 StampedLock) → Block
   ```
   - 关键确认：`HotKeyStorageEngine` 与 `TrackingStorageEngine` 位于 `TieringReadStorageEngine` **热层内侧**，因此冷层直读 SPI 在 `TieringReadStorageEngine` 未命中热层且无热层墓碑后触发，**100% 保持热层 `HotKeyReadCache`、`HeavyKeeper`、`TrackingStorageEngine` 与墓碑遮蔽语义不变**。
2. **冷命中四重冗余开销**：
   - `Block.findEntryV2` 第 650 / 726 行每次命中均执行 **`targetKey.clone()`**，但 `ColdStorageEngine.get(key)` 仅取 `entry.value()` 后立即丢弃 `KeyValueEntry` 与克隆的 `key`；
   - `Block.decodeEntryTailForFind` 每次全量 ZigZag 解码 `createTs`、`updateTs`、`version`，而 `get` 仅需 `deleted`、`expireTs` 与 `value`；
   - `Block` 分配 `byte[] value` + `KeyValueEntry`，`GetCommand` 再校验 `TypedValueCodec` 并包装 `new RespBulkString(value)`，`RespEncoder.writeBulkString` 再将 `value` 拷贝进 Netty `ByteBuf`（堆分配 + 两次内存拷贝）。

### 1.3 实勘摸出的 7 条隐性架构约束（红线清单）

| # | 隐性约束 | 实勘来源 | 对 Wave 11C 的硬性要求 |
| :--- | :--- | :--- | :--- |
| C1 | **多模块严格包边界** | [PackageBoundaryTest.java:71-100](../../tiering-cluster/src/test/java/io/tieringkv/architecture/PackageBoundaryTest.java#L71-L100) | `tiering-protocol` 必须**零内部依赖**；`tiering-storage` 禁止依赖 `command`/`network`（也不引入 Netty API 到 `StorageEngine` SPI）。`FastRespCommand` 归属 `io.tieringkv.protocol`，冷读拷贝回调 `ColdValueCopier` 仅用纯 JDK `ByteBuffer` 归属 `io.tieringkv.storage`。 |
| C2 | **存量 `RespDecoder` 构造契约** | [RespDecoderTest.java:20](../../tiering-protocol/src/test/java/io/tieringkv/protocol/RespDecoderTest.java#L20)、[RespZeroAllocCodecTest.java:40](../../tiering-protocol/src/test/java/io/tieringkv/protocol/RespZeroAllocCodecTest.java#L40)、[ProtocolEdgeTest.java:104](../../tiering-cluster/src/test/java/io/tieringkv/protocol/ProtocolEdgeTest.java#L104)、[ClusterGatewayInitializer.java:24](../../tiering-cluster/src/main/java/io/tieringkv/cluster/gateway/ClusterGatewayInitializer.java#L24) | 无参 `new RespDecoder()` 与 `RespDecoder.decodeSingle(ByteBuf)` 必须继续产出标准 `RespValue`（`RespArray`），不可破坏任何存量测试与旧 `ClusterCommandHandler`；`FastRespCommand` 仅由 `new RespDecoder(true)` 在 `ConnectionInitializer` 中启用。 |
| C3 | **控制面 100% 零偏差** | [CommandHandler.java:189-249](../../tiering-server/src/main/java/io/tieringkv/network/connection/CommandHandler.java#L189-L249)、[P0HardeningBackpressureAndShutdownTest.java](../../tiering-server/src/test/java/io/tieringkv/network/P0HardeningBackpressureAndShutdownTest.java) | `FastRespCommand` 必须经过完全一致的 `!metrics.accepting()`、`context.inMulti()` 串行屏障与入队（`EXEC` 快照/回滚）、`MSET` 串行屏障、`AclPolicy` 鉴权（含动态 `CONFIG SET requirepass` / `ACL SETUSER`）、`SlowLog` 记录、`memoryPressure` OOM 写拒绝，以及 `v7.1.0` 新增的 `maxInflightPerConnection=4096` / `resumeInflightWatermark=2048` `autoRead` 迟滞反压。 |
| C4 | **集群 `MSET` 2PC 路由契约** | [CoordinatorStorageEngine.java:106](../../tiering-cluster/src/main/java/io/tieringkv/runtime/CoordinatorStorageEngine.java#L106)、[MsetCommand.java:32](../../tiering-server/src/main/java/io/tieringkv/command/MsetCommand.java#L32) | `CoordinatorStorageEngine` 覆写的是 `applyBatch(BatchWriteRequest)`（走跨 Region 2PC）而非 `applyRawBatch`。`FastRespCommand(MSET)` 必须继续调用 `storage.applyBatch(...)`，严禁绕过 `applyBatch` 退化为逐键 `put` 破坏跨 Region 原子性。 |
| C5 | **`P0-10` 零堆外 UAF 与零共享视图变异** | [BlockCache.java:242-258](../../tiering-storage/src/main/java/io/tieringkv/cache/block/BlockCache.java#L242-L258)、`ADR-0397` | `BlockCache` 复用单 `node.readOnlyView` 供多线程在 `StampedLock.readLock()` 内并发绝对偏移读。冷读拷贝必须在 `StampedLock.readLock()` 保护期内同步完成且**严禁修改 `readOnlyView` 的 `position`/`limit`**、**严禁将 `DirectBufferPool` 池化堆外 `ByteBuffer` 切片逃逸出读锁或进入异步发送队列**。 |
| C6 | **同步 `CommandEngine.execute()` 返回类型兼容** | `CommandEngineTest` / `ExecCommand` / 上百个命令单测 | 直接调用 `CommandEngine.execute(RespCommand)` 或 `executeAsync(RespCommand, cb)` 的非网络调用方仍断言返回 `RespBulkString`。零拷贝预编码响应载体（若选用引用计数 `ByteBuf`）必须严格限定在 `CommandHandler` 网络边界内生产与释放，绝不泄漏给外部调用方。 |
| C7 | **零第三方新依赖 / 零虚拟线程钉死 / SpotBugs High 0** | 全局红线 | 仅使用 JDK 25 标准库与现有 Netty `ByteBuf` / `PooledByteBufAllocator`；热路径零 `synchronized` I/O，守住 `VirtualThreadPinned = 0` 与 `SpotBugs High = 0`。 |

---

## 2. Design Options & Trade-offs（方案对比与决策点）

以下 3 项核心设计权衡需 Tech Lead 拍板（推荐组合 **`1 / 1 / 1`**，若偏好零引用计数极简边界可选 **`1 / 2 / 1`**）：

### 决策点 1：RESP2 `FastCommand` 直解与零 Lambda 派发架构

| 选项 | 方案描述 | 复杂度 | 风险 | 预期收益 | 兼容性 |
| :--- | :--- | :---: | :---: | :--- | :--- |
| **选项 1（推荐）** | 在 `tiering-protocol` 新增扁平不可变 `FastRespCommand`（零内部依赖），由显式构造 `new RespDecoder(true)` 在 `ConnectionInitializer` 顶层零拷贝识别 `GET`/`SET`/`DEL`/`MSET` 并直出；`CommandHandler`/`CommandEngine` 新增直通派发 + `FastCompletion`（1 对象替代每请求 2 个捕获 Lambda + 去除成功路径 `new Outcome` + 复用 `batchOffer`）+ `AclPolicy`/`SlowLog` 零 `List` 重载；任意非匹配/边缘帧原位回卷 `readerIndex` 回落标准 `RespDecoder` | 中 | 低 | 单机热层分配 **`-55% ~ -68%`**，`SA_HOT_GET` 推上 **`1.4M–1.7M ops/s`**，`SA_HOT_MIX50` 反转回升 **`+25%–45%`**；集群 Gateway `cl-gw` 附带减分配 `~20%` | 100% 兼容存量单测与所有非热命令；一键回退 |
| **选项 2** | 原地改造 `RespArray`/`RespCommand` 去掉 `List.copyOf` 改为薄包装 | 低 | 极低 | 仍保留 `RespBulkString`×N + `ArrayList`×2 + 命令名 `byte[]` + 派发 Lambda，仅降 ~20–25% 分配，难以突破 `1.3M` | 100% 兼容，但弱化 `RespArray`/`RespCommand` 不可变防御性拷贝契约 |
| **选项 3** | 引入 Netty `Recycler` 跨线程池化复用 `FastRespCommand` 与 `FastCompletion` | 高 | 中高 | 额外减少 ~48 B/op，但在高并发跨线程（EventLoop → Worker → EventLoop）归还下易产生队列争用与悬垂字段脏读风险 | 维护成本高，违背简洁可靠原则 |

### 决策点 2：冷读 `Block` 零拷贝直写响应缓冲方案（严守 `P0-10`）

| 选项 | 方案描述 | 复杂度 | 风险 | 预期收益 | 兼容性 / `P0-10` 安全 |
| :--- | :--- | :---: | :---: | :--- | :--- |
| **选项 1（推荐）** | `tiering-storage` 定义纯 JDK `ColdValueCopier<R>` 回调 SPI，`Block.findLiveValueCached` 消除 `targetKey.clone()`、`KeyValueEntry` 与无用 `createTs`/`updateTs`/`version` 解码，在 `BlockCache` 悲观 `StampedLock.readLock()` 内直接校验 `TypedValueCodec` 并用 JDK 16+ 绝对偏移 `ByteBuffer.put(int, ByteBuffer, int, int)` 将值直写入**独立 Netty 池化 `ByteBuf`**（含 `$<len>\r\n...\r\n` 帧），封装为 `RespEncodedBuf`（仅在 `CommandHandler` 网络链路启用），由 `ResponseBatcher` 零堆拷贝写出并立即 `release()`；全异常/断连/停机路径闭环释放 + `ResourceLeakDetector.PARANOID` 门禁。同时 `ColdStorageEngine.get()` 也去除 `KeyValueEntry`/`targetKey.clone()` | 中 | 中低（需全路径释放审计与 `PARANOID` 证伪测试） | 彻底消除冷命中值 `byte[]` 堆分配（`decodeEntryTailForFind` 堆分配 **`-90%+`**）+ 省去 `RespEncoder` 二次堆→直接内存拷贝；叠加 `FastCommand` 后 `SA_COLD_GET_ZIPF (c=64, P=8)` 预期 **`+25%–40%`**（`850K–950K+ ops/s`） | 100% 守住 `P0-10`（`DirectBufferPool` 内存绝不逃逸读锁）；`ByteBuf` 仅由 `CommandHandler` 持有并释放；`StorageEngine` 零 Netty 依赖；一键回退 |
| **选项 2** | 复用同一 `Block.findLiveValueCached` + `ColdValueCopier<R>`，在 `BlockCache` 悲观读锁内将 `$<len>\r\n<val>\r\n` 一次性拷入**独立堆 `byte[]`**（`RespRawBulk`），由 `RespEncoder` 单次 `out.writeBytes(raw)` 写入 `ResponseBuffer` | 低 | 极低 | 消除 `targetKey.clone()`、`KeyValueEntry`、无用 VarInt 解码、`WRONGTYPE` 拷贝与 3 段编码；但每次冷命中仍分配 1 个堆 `byte[hdr+len+2]`（`decodeEntryTailForFind` 分配约 `-25%–35%`） | 100% 守住 `P0-10`，**零 Netty 引用计数生命周期与泄漏面**；实现最稳健 |
| **选项 3** | 仅改造 `ColdStorageEngine.get(key)` 跳过 `KeyValueEntry` 与 `targetKey.clone()`，不直写响应缓冲 | 极低 | 极低 | 仅省 `targetKey.clone()` + `KeyValueEntry`（约 ~80 B/op），保留 `byte[]` 分配、`RespBulkString` 与二次拷贝 | 改动最小但达不到冷读零拷贝直写目标 |

### 决策点 3：默认开关、热命令拦截范围与 Kill Switch 策略

| 选项 | 方案描述 | 复杂度 | 风险 | 兼容性 |
| :--- | :--- | :---: | :---: | :--- |
| **选项 1（推荐）** | 默认启用 `respFastCommand=true` 与 `coldZeroCopy=true`（让 26/26 CI 直接验收默认热路径）；`FastCommand` 严格只拦截 4 类无歧义高频形态：**`GET k`（argc=2）**、**`SET k v`（argc=3）**、**单键 `DEL k`（argc=2）**、**偶数参 `MSET k1 v1 ...`（argc >= 3 && odd）**；`SET EX/PX`、多键 `DEL`、错误参数个数、内联命令与所有其他命令原位回卷走标准 `RespDecoder` → `RespRequestParser`；保留两个独立 Kill Switch，优先级严格遵循 `显式构造 > CLI > JVM -D > ENV > YAML > 默认 true` | 低 | 极低 | 边缘语法/错误文案与存量 100% 逐字节一致，零语义漂移；生产可独立秒级回退任一子特性 |
| **选项 2** | 将 `SET k v EX/PX t`（argc=5）也纳入 `FastCommand` | 中 | 低中 | 需在快路径复制 `EX/PX <= 0`、整数溢出、语法错误等全部校验分支，增加双份逻辑维护风险 |
| **选项 3** | 默认关闭（opt-in） | 低 | 低 | 远端 26/26 CI 无法默认覆盖新代码路径，不符合 Wave 10B–11B 规范 |

---

## 3. Detailed Design & Data/Wire Format（详细设计与内存/并发模型）

> 本节按推荐方案 **`1 / 1 / 1`** 详述（若决策点 2 拍板选选项 2，则第 3.2 节中 `RespEncodedBuf` 替换为无引用计数的 `RespRawBulk(byte[])`，其余所有边界与设计完全一致）。

### 3.1 RESP2 `FastRespCommand` 协议层与控制面零偏差设计

#### 1) `io.tieringkv.protocol.FastRespCommand`（`tiering-protocol` 模块，零内部依赖）

```java
public final class FastRespCommand {
    public enum Opcode {
        GET("get"),
        SET("set"),
        DEL("del"),
        MSET("mset");
        private final String lowerName;
        // ...
    }
    private final Opcode opcode;
    private final byte[] key;       // GET / SET / 单键 DEL；MSET 时为 kvPairs[0]（路由键占位，实际走串行屏障）
    private final byte[] value;     // 仅 SET 非空
    private final byte[][] kvPairs; // 仅 MSET 非空，长度为偶数 >= 2
}
```

- 保持独立于 `sealed interface RespValue`，不污染 `RespEncoder` 穷举分支；
- 提供 `RespArray toRespArray()`（仅当测试检查或特殊兼容路径需要时按需物化，热路径永不调用）；
- 在 `tiering-server` 的 `CommandEngine` 提供 `toRespCommand(FastRespCommand)` 惰性转换方法，仅在 `context.inMulti()` 或注册表覆写了非标准命令实现时调用。

#### 2) `RespDecoder` 双构造与确定性回卷状态机（[RespDecoder.java](../../tiering-protocol/src/main/java/io/tieringkv/protocol/RespDecoder.java)）

- 构造函数：
  - `public RespDecoder()` → `this(false)`（100% 保留存量默认行为）；
  - `public RespDecoder(boolean emitFastCommands)` → 由 `ConnectionInitializer` 按开关配置传入。
- `decode(ctx, in, out)` 循环：
  ```java
  while (in.isReadable()) {
      int start = in.readerIndex();
      try {
          if (emitFastCommands && in.getByte(start) == (byte) '*') {
              FastRespCommand fast = tryParseFastCommand(in);
              if (fast != null) {
                  out.add(fast);
                  continue;
              }
              in.readerIndex(start); // 非匹配形态：无损回卷至帧头交标准 parseValue
          }
          out.add(parseValue(in, 0));
      } catch (IncompleteInputException e) {
          in.readerIndex(start);     // TCP 半包：无损回卷至帧头等待更多字节
          return;
      }
  }
  ```
- `tryParseFastCommand(ByteBuf in)` 严格协议防线：
  1. 跳过 `'*'`，调用现有 `readAsciiLong(in, "invalid multibulk length")`；校验 `argc < -1 || argc > MAX_ARRAY_LENGTH` 立即抛 `RespProtocolException`（与 `parseArray` 100% 同源）；
  2. 若 `argc < 2`，直接返回 `null`（回卷走标准 `parseValue`）；
  3. 检查首元素首字节：若 `!in.isReadable()` 抛 `IncompleteInputException`；若非 `'$'` 返回 `null`（回卷让标准 `parseValue` + `RespRequestParser` 报错）；
  4. 读取 `cmdLen = readAsciiLong(in, "invalid bulk length")`；若 `cmdLen < -1 || cmdLen > MAX_BULK_LENGTH` 立即抛 `RespProtocolException`；若 `cmdLen != 3 && cmdLen != 4` 返回 `null`；
  5. 检查 `in.readableBytes() < cmdLen + 2` → 抛 `IncompleteInputException`；
  6. 直接按绝对偏移对 `ByteBuf` 做 ASCII 大小写不敏感匹配（`(b >= 'A' && b <= 'Z') ? b + 32 : b` — 零 `byte[]` 分配），随后严格校验 `expectCrLf(in)`（若缺 `\r\n` 立即抛 `RespProtocolException`）：
     - `"get"` 且 `argc == 2` → 读取 1 个非 null bulk `key`（`readFastBulkBytes`）→ 返回 `FastRespCommand.get(key)`；
     - `"set"` 且 `argc == 3` → 读取 2 个非 null bulk `key`, `value` → 返回 `FastRespCommand.set(key, value)`；
     - `"del"` 且 `argc == 2` → 读取 1 个非 null bulk `key` → 返回 `FastRespCommand.del(key)`；
     - `"mset"` 且 `argc >= 3 && (argc & 1) == 1` → 分配单个 `byte[][] kv = new byte[argc - 1][]` 依次读入 → 返回 `FastRespCommand.mset(kv)`；
     - 其余任何情况（包括 `cmdLen` 不匹配、参数个数不符、某参数首字节非 `'$'` 或长度 `== -1`）一律返回 `null`，由外层 `in.readerIndex(start)` 回卷交标准 `parseValue` 处理。
  7. `readFastBulkBytes(ByteBuf in)` 复用 `MAX_BULK_LENGTH` 上限校验与 `expectCrLf(in)`：**长度超限或尾部缺 `\r\n` 直接 Fail-Closed 抛 `RespProtocolException`，绝不放过 OOM 大包或畸形帧**。

#### 3) `CommandHandler` 控制面零偏差与零 Lambda 完成路径

- `channelRead(ctx, msg)`：
  - 新增 `if (msg instanceof FastRespCommand fast)` 分支，与 `RespValue` 分支共享同一套控制面逻辑：
    - `!accepted` 直接忽略；
    - `!metrics.accepting()` 立即返回 `ERR server shutting down` 经 `sequencer.complete` 保序；
    - `needsSerialBarrier(FastRespCommand)`：当 `context != null && context.inMulti()` 或 `fast.opcode() == MSET` 返回 `true`，其余返回 `false`；
    - `PendingCommand` 持有 `Object command`（`RespCommand` 或 `FastRespCommand`），统一走 `deferred` 队列与 **`maybePauseAutoRead(ctx)` / `maybeResumeAutoRead(ctx)`**（严格守住 `maxInflightPerConnection = 4096` 与半水位迟滞恢复）。
- 消除热路径每请求 4 处对象分配：
  1. 缓存实例字段 `private final Consumer<RespValue> batchOffer = this::offerToBatcher;`；
  2. `complete()` 成功路径（`error == null`）直接跳过 `new Outcome(response, false)`；
  3. 引入扁平完成对象 `FastCompletion implements BiConsumer<RespValue, Throwable>, Runnable`：承载 `(ctx, sequence, response, error)`，同步回落直接调 `complete(...)`，跨线程回 EventLoop 时 `ctx.executor().execute(this)`（1 个对象替代原有 2 个捕获 Lambda）；
  4. `CommandEngine` 暴露包内/公开直通入口 `executeFastAsync(FastRespCommand fast, boolean allowDirectResponseBuf, BiConsumer<RespValue, Throwable> callback)`：
     - `inMulti()` 或命令已被自定义覆写（`!standardGet` / `!standardSet` / `!standardDel` / `!standardMset`）→ `toRespCommand(fast)` 回落标准 `executeAsync`；
     - `GET` + `storage.supportsAsyncGet()`（集群 Gateway！）→ 走无 `RespCommand` 分配的 `tryExecuteFastAsyncGet(fast.key(), captured, callback)`；
     - `GET`（单机）→ 提交扁平 `FastGetTask` 到 `KeyShardExecutor`，执行 `aclPolicy.authorizeSingleKey` + 冷读零拷贝直读 SPI（见 3.2）+ `slowLog.recordSingleKey`；
     - `SET` / 单键 `DEL` → 与 `BatchWriteCommandTask` 共享同一 `batchKey() = CommandEngine.this`，以扁平 `FastBatchWriteTask` 参与 `KeyShardExecutor` 同分片批量聚合，批量内统一走 `aclPolicy.authorizeSingleKey`、`memoryPressure`、`storage.applyWriteBatch`、`slowLog.recordKeyValue`/`recordSingleKey`；
     - `MSET` → 在 `CommandHandler` 串行屏障保护下提交至分片执行器，执行 `aclPolicy.authorizeKeyPairs`、`memoryPressure` 校验、构造 `BatchWriteRequest` 调用 **`storage.applyBatch(...)`**（100% 保持单机装饰器链与集群 Gateway 2PC 原子性）、`slowLog.recordArgs`。

#### 4) `AclPolicy` 与 `SlowLog` 零 `List<byte[]>` 重载

- **`AclPolicy`（[AclPolicy.java:131-164](../../tiering-server/src/main/java/io/tieringkv/security/AclPolicy.java#L131-L164)）**：
  - 新增 `authorizeSingleKey(String authenticatedUser, String lowerCmd, byte[] key)` 与 `authorizeKeyPairs(String authenticatedUser, String lowerCmd, byte[][] kvPairs)`；
  - 默认 `default` 用户（`enabled && nopass && allCommands && allKeys`）下 0 集合分配、0 `toLowerCase`、0 `extractKeys`；当启用密码、禁用用户、限制命令类别或限制 `~keyPrefix*` 键模式时，调用完全相同的 `UserRule.allowsCommand` / `allowsKey` 逻辑，返回逐字节一致的 `NOAUTH` / `NOPERM` 错误文本。
- **`SlowLog`（[SlowLog.java:51-75](../../tiering-server/src/main/java/io/tieringkv/observability/SlowLog.java#L51-L75)）**：
  - 新增 `recordSingleKey(String lowerCmd, byte[] key, long durationNanos)`、`recordKeyValue(String lowerCmd, byte[] key, byte[] value, long durationNanos)`、`recordArgs(String lowerCmd, byte[][] args, long durationNanos)`；
  - 先检 `threshold < 0 || (durationNanos / 1_000L) < threshold` 快速返回（99.999% 请求零分配），仅触发慢日志阈值时再组装 `List<byte[]>` 委托现有 `sanitizeArgs` 逻辑入队。

---

### 3.2 冷读 `Block` 零拷贝直写响应缓冲与 `P0-10` 内存安全模型

#### 1) 纯 JDK 拷贝回调 SPI（零 Netty 依赖，守住 `PackageBoundaryTest`）

在 `tiering-storage` 定义：
```java
package io.tieringkv.storage;

import java.nio.ByteBuffer;

/**
 * 冷层只读值拷出回调（Wave 11C / ADR-0401）：
 * 严格在 BlockCache 分片悲观 StampedLock.readLock() 保护期内同步执行；
 * 实现方必须在本方法返回前把 [offset, offset + length) 拷入独立目标缓冲，
 * 严禁修改 src 的 position/limit 或将 src 引用/切片逃逸至锁外（严守 P0-10）。
 */
@FunctionalInterface
public interface ColdValueCopier<R> {
    R copyLiveValue(ByteBuffer src, int offset, int length);
}
```
在 `StorageEngine` 增加默认方法（`AbstractStorageDecorator` 透传，`TieringReadStorageEngine` 覆写）：
```java
default <R> R readColdDirectOrHot(byte[] key,
                                  Function<byte[], R> hotMapper,
                                  ColdValueCopier<R> coldCopier,
                                  R notFound) {
    byte[] value = get(key);
    return value == null ? notFound : hotMapper.apply(value);
}
```
`TieringReadStorageEngine.readColdDirectOrHot(...)` 逻辑：
1. 先执行 `byte[] hot = delegate.get(key);` → 若非 null 返回 `hotMapper.apply(hot)`（100% 经过 `TrackingStorageEngine` → `HotKeyStorageEngine` → `WALStorageEngine` → `MemTable`）；
2. 若 `delegate.hasTombstone(key)` 返回 `notFound`（100% 守住热层删除墓碑遮蔽冷层旧值）；
3. 若全局开启冷读零拷贝，则调用 `cold.readLiveValue(key, hotMapper, coldCopier, notFound)`；若 Kill Switch 关闭则回落 `byte[] coldVal = cold.get(key); return coldVal == null ? notFound : hotMapper.apply(coldVal);`。

#### 2) `BlockCache` 零分配多参只读查询 + `Block.findLiveValueCached`

1. **`BlockCache`（[BlockCache.java:83-86](../../tiering-storage/src/main/java/io/tieringkv/cache/block/BlockCache.java#L83-L86)）**：
   - 新增静态函数式接口 `BlockReadQuery<P1, P2, R>` 与重载：
     ```java
     public <P1, P2, R> R queryReadOnly(
             CacheKey key, P1 p1, P2 p2, long timestamp,
             BlockReadQuery<P1, P2, R> reader, R missSentinel)
     ```
   - 与现有 `queryReadOnly` 完全一致地在 `S3FifoShard` 的 16 分条悲观 `StampedLock.readLock()` 内调用 `reader.apply(node.readOnlyView, p1, p2, timestamp)`，**严禁 `tryOptimisticRead()`**，调用方传静态方法引用 `Block::findLiveValueCached`（零 Lambda / 零装箱 / 零 `asReadOnlyBuffer()`）。
2. **`Block.findLiveValueCached`（[Block.java](../../tiering-storage/src/main/java/io/tieringkv/storage/cold/Block.java)）**：
   - 使用内部哨兵 `COLD_STOP_TOMBSTONE` / `COLD_STOP_EXPIRED` 区分“键不在本块/本表（继续查旧表）”与“在更新表命中墓碑或过期条目（立即终止并视作未命中，绝不复活旧表旧值）”；
   - 复用现有 v2 Restart 二分 + 8B SWAR + 增量 LCP 跳过（以及 v1 线性兼容路径）；
   - 命中键后进入 `decodeLiveValueTailForFind(buf, pos, end, valueLen, nowMillis, copier)`：
     - 校验 `flags` 合法位；若 `FLAG_DELETED` 置位（且 `valueLen == 0`，否则抛 `ColdCorruptionException`）→ 返回 `COLD_STOP_TOMBSTONE`；
     - `skipVarInt64` 跳过 `createTs`；若 `!sameCreateUpdate` 则 `skipVarInt64` 跳过 `updateDelta`；
     - 若 `hasExpire` 解码 `expireTs`，若 `expireTs >= 0 && nowMillis >= expireTs` → 返回 `COLD_STOP_EXPIRED`；
     - `skipVarInt64` 跳过 `version`；
     - 校验 `valueLen <= end - pos`（否则抛 `ColdCorruptionException`）；
     - **直接在当前 `StampedLock.readLock()` 保护期内调用 `copier.copyLiveValue(buf, pos, valueLen)`**，返回其结果！
   - 全程：**0 `targetKey.clone()`、0 `KeyValueEntry`、0 `createTs`/`updateTs`/`version` ZigZag 解码**。
   - 同时让 `ColdStorageEngine.get(byte[] key)` 也复用 `readLiveValue(key, Function.identity(), COPY_HEAP_BYTES, null)`，使 `MGET`/`EXISTS` 等其他读取路径同步摆脱 `KeyValueEntry` 与 `targetKey.clone()`。
3. **`ColdStorageEngine.readLiveValue` 的 `pending` 与 Cache-Miss 路径**：
   - `pending` 命中：已位于堆内 `KeyValueEntry`，校验 `isLive(now)` 后直接走 `hotMapper.apply(entry.value())`（零额外拷贝）；若已删除/过期返回 `notFound`；
   - `BlockCache` 命中：在 `StampedLock.readLock()` 内由 `copier` 同步拷出并立即解锁；
   - `BlockCache` 未命中：经现有 `Block.verifyAndDecompress(raw)` 验签解压（维持 `try-finally` 归还临时池缓冲，零堆外泄漏）→ 对 `prepared` 调用 `Block.findLiveValue(prepared, key, copier, now, false)` → `blockCache.put(cacheKey, prepared)`。

#### 3) `TypedValueCodec` 原地校验与 `RespEncodedBuf` 生命周期闭环（选项 1）

1. **`TypedValueCodec.isTyped(ByteBuffer buf, int offset, int length)`（[TypedValueCodec.java](../../tiering-storage/src/main/java/io/tieringkv/storage/types/TypedValueCodec.java)）**：
   - 仅执行 3 次绝对偏移读（`buf.get(offset) == 'T' && buf.get(offset + 1) == 'K' && typeOfByte(buf.get(offset + 2)) != null`），零堆分配判断是否为非 STRING 复合类型；若非 STRING，直接返回静态单例 `TypeSupport.wrongType()`（零缓冲分配！）。
2. **在 `StampedLock.readLock()` 内直写独立 Netty 池化 `ByteBuf`**：
   - 若 `length == 0`，直接返回静态单例 `RespBulkString.EMPTY`（零分配！）；
   - 否则计算 RESP Bulk 帧总长度 `total = headerLen(length) + length + 2`，向 `PooledByteBufAllocator.DEFAULT.ioBuffer(total, total)` 借取一块**完全独立于 `DirectBufferPool` 的 Netty 池化直接内存 `ByteBuf`**；
   - 写入 `$<length>\r\n`（复用 `RespEncoder` 预建 `SMALL_BULK_HEADERS[0..1024]`）；
   - 通过 JDK 16+ 绝对偏移零切片零分配 API 完成直接拷贝：
     ```java
     int valStart = out.writerIndex();
     ByteBuffer dstNio = out.internalNioBuffer(valStart, length);
     dstNio.put(dstNio.position(), src, offset, length); // 绝对偏移（含 PooledDirectByteBuf 非零 chunk 偏移），不修改 src.position()/limit()！
     out.writerIndex(valStart + length);
     out.writeByte('\r').writeByte('\n');
     ```
     （若因异常失败在 `catch` 内立即 `out.release()` 后重抛，零泄漏）；
   - 包装为 `new RespEncodedBuf(out)`（`tiering-protocol` 中新增 `RespValue` permitted final 子类，支持 `retain`/`release` 保护与幂等安全释放）。
   - **此时拷贝已全部完成，`BlockCache` 立即释放 `StampedLock.readLock()`；`DirectBufferPool` 堆外内存从未离开读锁半步！**
3. **跨 `CommandHandler` → `ResponseSequencer` → `ResponseBatcher` 确定性释放闭环**：
   - `ResponseBuffer.append(RespValue, RespVersion)` / `RespEncoder.write` / `writeV3`：
     - 当 `value instanceof RespEncodedBuf encoded`：在 `try { out.writeBytes(buf, buf.readerIndex(), buf.readableBytes()); } finally { encoded.releaseOnce(); }` 内完成拷贝（或当 `ResponseBuffer` 为空且 `noMorePending == true` 时由 `ResponseBatcher` 直接零二次拷贝 `flusher.accept(encoded.detachBuf())` 移交给 Netty 写出释放！）；
     - RESP2 与 RESP3 的 Bulk String 线格式完全一致（`$<len>\r\n<bytes>\r\n`），`RespNull` 仍走 `RespEncoder.write(out, RespNull.BULK_STRING, version)` 输出 `$-1\r\n`（RESP2）或 `_\r\n`（RESP3）。
   - 全异常/断连/乱序兜底释放：
     - `CommandHandler.complete`：`!ctx.channel().isActive()` 时立即释放 `RespEncodedBuf`；
     - `CommandHandler.channelInactive`：调用 `sequencer.releaseAll()` 释放环形槽位与 `overflow` 中全部未排出 `RespEncodedBuf`；
     - `CommandEngine.FastGetTask` 构造/回调提交失败（`!submitted` 或回调抛异常）时释放已构造的 `RespEncodedBuf`。

---

## 4. Kill Switch & Rollback Plan（独立开关与一键回退方案）

提供两个完全正交的独立开关，允许线上在不重启数据格式、不降级版本的前提下秒级关闭任一优化：

| 子特性 | 配置载体与键名 | 默认值 | 回退行为 |
| :--- | :--- | :---: | :--- |
| **RESP2 FastCommand 直解管线** | 构造参数 > CLI `--resp-fast-command=<bool>` > JVM `-Dtieringkv.protocol.fast-command=<bool>` > ENV `TIERING_RESP_FAST_COMMAND=<bool>` > YAML `server.resp-fast-command` | `true` | `ConnectionInitializer` 以 `new RespDecoder(false)` 装配，100% 退回原有 `RespArray → RespRequestParser → RespCommand` 标准管线 |
| **冷读 Block 零拷贝直写** | 构造参数 > CLI `--cold-zero-copy=<bool>` > JVM `-Dtieringkv.storage.cold-zero-copy=<bool>` > ENV `TIERING_COLD_ZERO_COPY=<bool>` > YAML `storage.cold-zero-copy` | `true` | `TieringReadStorageEngine` 与 `CommandEngine` 跳过直写回调，退回原有 `cold.get(key)` → `RespBulkString` 路径 |

- **优先级红线**：严格对齐 Wave 10D–11B 规范 **`显式编程构造参数（单测用） > CLI > JVM -D > ENV > YAML > 默认 true`**，确保容器挂载默认 `application.yaml` 时仍可通过环境变量或 `-D` 紧急关停。
- **Fail-Closed 解析**：非法布尔值拒绝启动或按 `TieringConfig` 校验报错（系统属性/环境变量遵循与 Wave 11A/11B 一致的显式 `"false"` / `"0"` 关闭语义并在启动日志打印生效状态）。

---

## 5. Falsification Test Plan（对抗性证伪测试计划）

新增专项证伪套件（`tiering-protocol` + `tiering-server` + `tiering-storage`），专攻边界击穿与内存安全：

1. **RESP2 协议边界与畸形帧证伪（`Wave11CFastCommandProtocolTest`）**：
   - **逐字节 TCP 半包 & 粘包突发**：混合 `GET`/`SET`/`DEL`/`MSET`/`PING`/`SET EX`/`DEL k1 k2`/内联命令拼成连续字节流，以 `1B`、`2B`、`7B` 随机切分喂入 `EmbeddedChannel(new RespDecoder(true))`，验证解码序列与 `new RespDecoder(false)` 语义 100% 等价；
   - **大小写混合 & 二进制安全载荷**：`gEt`/`SeT`/`dEl`/`mSeT`、含 `\r\n` / `0x00` / 非 UTF-8 字节的 key/value、空串 `""` 值，验证逐字节无损；
   - **OOM 大包 & 畸形帧 Fail-Closed**：`$536870913\r\n`（超 `MAX_BULK_LENGTH`）、`*1048577\r\n`（超 `MAX_ARRAY_LENGTH`）、`$-2\r\n`、载荷尾缺 `\r\n`、非 bulk 参数 `*2\r\n$3\r\nGET\r\n:1\r\n`、错误参数个数 `*1\r\n$3\r\nGET\r\n` / `*4\r\n$3\r\nMSET\r\n...` → 验证与关闭 FastCommand 时异常类型/错误响应逐字节一致。
2. **控制面零偏差证伪（`Wave11CControlPlaneParityTest`）**：
   - **ACL 鉴权动态一致性**：`requirepass` 未认证拒绝（`NOAUTH`）、`ACL SETUSER u1 on >pw ~app:* +get -set` 对 `GET app:1`（允许）、`GET sys:1`（`NOPERM`）、`SET app:1 v`（`NOPERM`）、`MSET app:1 v1 sys:2 v2`（`NOPERM`）全覆盖，并在运行期 `CONFIG SET requirepass` 动态切换后即时生效；
   - **`MULTI`/`EXEC`/`DISCARD`/`WATCH` 事务一致性**：事务内执行 `FastRespCommand`（`SET`/`GET`/`DEL`/`MSET`）正确返回 `+QUEUED`，`EXEC` 顺序执行并支持 `WATCH` 乐观锁冲突返回 `*-1` 与出错全量回滚；
   - **`SlowLog` 与 `OOM` 写拒绝一致性**：设置 `slowlog-log-slower-than 0` 验证 `GET`/`SET`/`DEL`/`MSET` 均精确录入 `SLOWLOG GET`；触发 `memoryPressure=true` 时 `SET`/`MSET` 拒绝返回 `OOM`，`GET`/`DEL` 正常放行；
   - **`v7.1.0` `maxInflightPerConnection` 反压一致性**：用 `FastRespCommand` 复刻 [P0HardeningBackpressureAndShutdownTest](../../tiering-server/src/test/java/io/tieringkv/network/P0HardeningBackpressureAndShutdownTest.java) 的迟滞门控验证（`maxInflight=4` 暂停 `autoRead`，回落至 `2` 恢复，FIFO 零丢命令）；
   - **Kill Switch 回退验证**：分别关闭 `--resp-fast-command=false` 与 `--cold-zero-copy=false` 验证生效与结果等价；
   - **集群 Gateway `MSET` 跨 Region 2PC 回归**：确认 `GatewayRuntime` 启用 `FastCommand` 后跨 Region `MSET` 仍走 `CoordinatorStorageEngine.applyBatch` 原子提交。
3. **冷读零拷贝 `P0-10` 与零泄漏证伪（`Wave11CColdZeroCopyFalsificationTest`）**：
   - **64 线程高并发冷读 + 极限容量 `BlockCache` 狂淘汰 + 并发 `Compaction`/`invalidate`/`clear`**：以容量仅 `32` 块（强制高频驱逐回收 `DirectBufferPool` 堆外块）跑 64 线程并发冷读 10 万+次，对每条返回的 RESP 载荷逐字节比对 SHA/内容，断言 **0 字节篡改（0 UAF）、0 异常**，结束后 `blockCache.clear()` 校验 `DirectBufferPool` 活跃字节数精确归零；
   - **Netty `ResourceLeakDetector.Level.PARANOID` 零泄漏**：压测高并发冷读、乱序完成、客户端流水线中途强断连接（`channelInactive`）、RESP2 与 RESP3 协议切换、冷层 `WRONGTYPE`（冷 Hash/JSON 键执行 `GET`）、空值 `""`、冷层 TTL 过期键、热层墓碑遮蔽冷层旧键、老表旧值被新表墓碑覆盖等全场景，强制 GC 后断言 Netty 零泄漏报告；
   - **v1 + v2 SSTable 向前兼容**：分别对 v1 与 v2（无压缩 / LZ4）黄金 SSTable 走冷读零拷贝路径，校验与 `cold.get()` 逐字节等价。

---

## 6. Quantified Go/No-Go Gate & Validation Commands（量化验收门禁与命令）

### 6.1 3 轮交替 A/B 与 JFR 量化门禁（WSL2 原生 `ext4` + JDK 25 + ZGC）

基线对照：`A = develop @ a16ee67d` vs `B = feat/v7.2-wave11c-resp-fast-command-and-cold-zero-copy`（3 轮交替 `A1 → B1 → A2 → B2 → A3 → B3`，取中位数）：

| 维度 | 验收场景 | 量化 Go/No-Go 门禁 |
| :--- | :--- | :--- |
| 单机热层吞吐 | `SA_HOT_GET (c=64, P=16)` | **`>= 1,450K ops/s`**（相对基线 `+25%+`） |
| 单机热层混合 | `SA_HOT_MIX50 (c=64, P=16)` | 彻底扭转 `v7.1.0` 回退，**`>= 1,100K ops/s`**（相对 `843K–888K` **`+25%+`**） |
| 单机热层低并发 | `SA_HOT_GET (c=16, P=1)` / `SA_HOT_SET (c=16, P=1)` | 零回退，目标 **`+5%–15%`** |
| 单机冷层端到端 | `SA_COLD_GET_ZIPF (c=64, P=8)` | **`>= 850K ops/s`**（相对 `680K` **`+25%+`**） |
| 单机冷层低并发 | `SA_COLD_GET_ZIPF (c=16, P=1)` / `SA_COLD_MISS (c=16, P=1)` | 零回退，目标 **`+5%–15%`** |
| JFR 堆分配归因 | `sa-hot.jfr` / `sa-cold.jfr` | `sa-hot` 单操作堆分配 **`-45%+`**；`sa-cold` 中 `Block.decodeEntryTailForFind` 堆分配 **`-80%+`**（若选选项 1）或 **`-25%+`**（若选选项 2） |
| 集群 Gateway 附带收益 | `CL_GET (c=64, P=8)` 抽验 | 零回退（预期 `+5%–15%` 且 `cl-gw` 协议分配下降） |
| 稳定性与健康度 | 全部轮次 × 全部场景 | `errors = 0`、`log_errors = 0`、`jdk.VirtualThreadPinned (>= 20 ms) = 0`、默认 ZGC（无 `heap-ratio` 覆写）`0 OOM`、Netty `PARANOID` `0 leaks` |

### 6.2 本地 WSL2 与远端 CI 验证命令

```bash
# 1. WSL2 原生 ext4 全量编译、单测、证伪测试与 SpotBugs High 0 bugs
mvn -B -N install
mvn -B -pl tiering-protocol,tiering-storage,tiering-server,tiering-cluster \
    -Dsurefire.excludedGroups=benchmark test spotbugs:check

# 2. 按 wsl-ab-jfr-bench 在 WSL2 /var/tmp 原生 ext4 执行 3 轮交替 A/B + JDK 25 JFR 归因
#    覆盖 SA_HOT（GET/SET/MIX50）+ SA_COLD（GET_ZIPF/MISS）+ CL_GET 抽验

# 3. 验收通过后 --no-ff 合入 develop 并盯远端 Linux CI 26/26 全绿
#    重点核验：spotbugs-high / kernel-coverage-gate / security-scan /
#             jepsen-e2e / block-device-chaos / helm-cluster-pitr-kind-e2e / docker-compose-s3-e2e
```

---

## 7. Proposed Atomic Commit Plan（待批准后按此顺序推进）

1. `feat(protocol)`: 新增 `FastRespCommand`、`RespEncodedBuf`（或选项 2 `RespRawBulk`）、`RespDecoder(boolean emitFastCommands)` 零分配直解与确定性回卷、`RespEncoder` 零拷贝支持及协议边界单测。
2. `perf(server)`: `AclPolicy` / `SlowLog` 零 `List<byte[]>` 重载、`CommandHandler` 双通道（控制面与 `maxInflight=4096` 100% 统一 + `FastCompletion` 去双 Lambda/去 `Outcome`）及 `CommandEngine` 扁平热派发（含 `GET`/`SET`/`DEL`/`MSET` 与 Gateway 无 `RespCommand` 异步 `GET`）与 Kill Switch 配置接线。
3. `perf(storage)`: 新增纯 JDK `ColdValueCopier<R>`、`TypedValueCodec.isTyped(ByteBuffer, int, int)`、`BlockCache.queryReadOnly` 多参重载、`Block.findLiveValueCached`（零 `targetKey.clone()` / 零 `KeyValueEntry` / 零无用 VarInt 解码）、`ColdStorageEngine.readLiveValue` 与 `TieringReadStorageEngine.readColdDirectOrHot`，接入 `CommandHandler`/`ResponseBatcher`/`ResponseSequencer` 确定性释放闭环与冷读 Kill Switch。
4. `test(server,storage,protocol)`: 落地 `Wave11CFastCommandProtocolTest`、`Wave11CControlPlaneParityTest`、`Wave11CColdZeroCopyFalsificationTest`（含 64 线程 `P0-10` 极限淘汰与 Netty `PARANOID` 零泄漏证伪）。
5. `docs(benchmark)`: WSL2 3 轮交替 A/B + JFR 验收归档 `docs/benchmark/v7.2.0-wave11c-report.md`，并更新 `ADR-0401` 状态为 `Accepted`。

---

## 8. Implementation Finalization Notes（Round 2 JFR 闭环调优定稿记录）

Round 1 落地后，WSL2 JFR 采样定位出两处热路径隐性开销并已随提交 `4da9d3b0` 闭环解决（与上文红线及 Kill Switch 100% 对齐）：

1. **`KeyShardExecutor` 迁移至 Netty `FastThreadLocalThread`**：消除非 FastThreadLocal 线程调用 `PooledByteBufAllocator.DEFAULT.ioBuffer()` / `internalNioBuffer()` 绕过 `PoolThreadCache`/`Recycler` 引发的 `743.20 MB (21.0%) DirectByteBuffer.duplicate` 分配风暴。
2. **EventLoop 空闲分片内联直写 `ResponseBuffer`（热/冷双命中）**：
   - 新增 `CommandExecutor.supportsInlineRead(byte[] key)`（`KeyShardExecutor` 仅在目标分片 `inFlightPerShard[shard] == 0` 时返回 `true`）与 `CommandEngine.InlineGetSink` / `InlineGetBridge`（归属 `io.tieringkv.command`，保持零 `network` 包依赖，通过 `PackageBoundaryTest` 5/5）；
   - `CommandHandler` 仅当连接无未完成前序请求（`sequencer.hasPending() == false`）、无延迟队列、不在 `MULTI`、且 `supportsInlineRead(key)` 为真时，在 EventLoop 线程内通过 `TieringReadStorageEngine.tryReadCachedDirectOrHot` 直接将热命中或 `BlockCache` 内存命中（在悲观 `StampedLock.readLock()` 保护期内）一次性直写入当前连接 `ResponseBuffer`；任何冷层 `BlockCache` 未命中、自定义命令覆写或 `inFlightPerShard > 0` 场景均无损回落原有分片异步路径，既守住单键 RYOW 线性一致性（由 100 轮流水线 `SET+GET` 证伪测试覆盖），又绝不在 EventLoop 上执行阻塞磁盘 I/O。
3. **移除 `TrackedBatchTask` 二次包装与自适应 `ResponseBuffer` 初始容量**：`BatchableShardTask` 改为自带 `shard` 字段避免写批次每任务多分配一层包装对象；`ResponseBuffer` 改为按批次初始容量（`4 KiB` 起步）自适应扩容，降低小批次写/冷读缓冲开销。
4. **`PooledDirectByteBuf.internalNioBuffer` 绝对偏移修正**：使用 `dstNio.put(dstNio.position(), src, offset, length)` 替代 `dstNio.put(0, ...)`，确保 Netty 4 MiB `PoolChunk` 非零切片偏移精确无误。
