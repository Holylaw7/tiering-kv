# Tiering-KV v7.2.1 零代码 JVM 省内存 A/B 实测报告（实验 5：`--profile=compact` 参数定型）

> **文档编号**：`07-v7.2.1-jvm-compact-profile-ab.md`  
> **测试日期**：2026-12-17  
> **测试版本**：`tiering-server-7.2.1-shaded.jar`（Java 25 LTS，零代码修改）  
> **统一约束**：4C8G Cloud ECS，严格限制 **`1C1G` 无 Swap**（`systemd-run --scope -p CPUQuota=100% -p MemoryMax=1G -p MemorySwapMax=0`），`memory.limit=128MiB`；统一灌入 **`100,000 × 2 KB` 不可压缩随机字节**（所有完成组冷层落盘体积均精确为 **`207 MiB`**，WAL `33 MiB`），随后执行 12 秒 12 并发 `80% GET / 20% SET` 混合压测，通过 `/proc/<pid>/smaps_rollup` 精确拆解 `RSS / Pss_Anon / Pss_Shmem / Pss_File`。  
> **核心目的**：在不改一行 Java 代码的前提下，量化 `MALLOC_ARENA_MAX=2` 与不同 GC（ZGC / G1GC / SerialGC）在 `1C1G` 硬限下的真实内存节省与延迟影响，为 Stage 3（`v7.3.0`）的 `--profile=compact` 锁定实测最优 JVM 组合。

---

## 1. 核心结论一览

1. **颠覆默认认知：在 `1C1G` 小堆（`<= 512 MiB`）场景下，G1GC 全面胜过 ZGC**：
   - **`A3_G1_COMPACT`（`MALLOC_ARENA_MAX=2` + G1GC）** 以 **`559 MiB` 总 RSS**（空载仅 **`103 MiB`**）夺得省内存冠军，比调优后的 ZGC（`673 MiB`）**直接少吃 `114 MiB`（-17.0%）**；
   - 更关键的是，扣除所有组一致的 `230 MiB` 文件页（`.sst` mmap）后，**`A3_G1_COMPACT` 的不可回收底噪（`Pss_Anon + Pss_Shmem`）仅为 `326 MiB`**——对比实验 1B 默认 ZGC 的 `~690 MiB`，**零代码直接砍掉一半以上（`~364 MiB`）**；
   - 性能上 `A3_G1_COMPACT` 不仅没输，混合吞吐 **`3,325.9 ops/s`** 还反超调优后的 ZGC（`3,117.5 ops/s`）**+6.7%**，`P99` 延迟（`40.08 ms` vs `40.68 ms`）完全持平。
2. **单核吞吐与 P99 王者是 `SerialGC`（`A4_SERIAL_1C`）**：
   - 在 `1C` 下由于完全没有后台并发 GC 线程争抢唯一 CPU 核心，`A4_SERIAL_1C` 拿下了全场最快灌库（`6.83s`）、最高吞吐（**`3,675.9 ops/s`**，比 ZGC 高 **+17.9%**）与最低 `P99`（**`36.32 ms`**），但不可回收内存（`392 MiB`）比 G1GC 多 `66 MiB`。
3. **`MALLOC_ARENA_MAX=2` + `ZUncommit` 同样立竿见影**：
   - 即便保留 ZGC（`A2_ZGC_TUNED`），将 `MALLOC_ARENA_MAX=2` 与 `-XX:SoftMaxHeapSize=320m -XX:+ZUncommit -XX:ZUncommitDelay=5` 组合后，`Pss_Anon` 被稳稳压在 **`140 MiB`**（对比实验 1A 未限制时的 `397 MiB` 下降显著），`Pss_Shmem` 压至 `301 MiB`，总 RSS 压至 `673 MiB`。

---

## 2. 4 组 A/B 实测全维度对比（`1C1G` 硬限，`207 MiB` 不可压缩冷数据）

| 组别 | 环境变量 & JVM 参数 | 空载 `RSS` | 压后总 `RSS` | 不可回收底噪（`Anon+Shmem`） | `Pss_File`（`.sst` mmap） | 灌库耗时（100k） | 混合吞吐（ops/s） | `P50` / `P95` / `P99`（ms） |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | :---: |
| **`A1_ZGC_DEFAULT`** | 默认无 `MALLOC_ARENA_MAX`<br>`-XX:+UseZGC -Xms256m -Xmx512m` | `126 MiB` | *连接中断*（`165 MiB`） | *参考实验 1B：`~690 MiB`* | — | 灌库中途断连* | — | — |
| **`A2_ZGC_TUNED`** | `MALLOC_ARENA_MAX=2`<br>`-XX:+UseZGC -Xms128m -Xmx512m -XX:SoftMaxHeapSize=320m -XX:+ZUncommit -XX:ZUncommitDelay=5` | `130 MiB` | `673 MiB` | `441 MiB`（`140+301`） | `229 MiB` | `7.71s` | `3,117.5` | `2.04` / `7.14` / `40.68` |
| **`A3_G1_COMPACT`（推荐默认）** | `MALLOC_ARENA_MAX=2`<br>`-XX:+UseG1GC -Xms128m -Xmx512m -XX:MaxGCPauseMillis=20 -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30` | **`103 MiB`** | **`559 MiB`** | **`326 MiB`**（`326+0`） | `230 MiB` | `7.37s` | `3,325.9` | `2.09` / `7.47` / `40.08` |
| **`A4_SERIAL_1C`** | `MALLOC_ARENA_MAX=2`<br>`-XX:+UseSerialGC -Xms128m -Xmx512m -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30` | `117 MiB` | `624 MiB` | `392 MiB`（`392+0`） | `229 MiB` | **`6.83s`** | **`3,675.9`** | **`2.05` / `6.38` / `36.32`** |

> **注（*）**：`A1_ZGC_DEFAULT` 在灌库阶段收到 `Connection closed by server`（服务端进程存活 `Rss=165 MiB`，仅断开客户端 TCP），可能与单批 `500 × 2KB = 1 MiB` 大 Pipeline 写入瞬间触发服务端读缓冲/背压保护或连接异常有关；A2/A3/A4 均 0 错误完整通过。

---

## 3. 工程推演：与 Stage 3 `pread` 改造叠加后的最终 `1C1G` 账本

本次实验 5 已经证明：**仅靠零代码 `A3_G1_COMPACT` 参数，不可回收底噪就从 `~690 MiB` 降到了 `326 MiB`**，此时 `1C1G` 容器中剩余可用给冷层缓存的空间已从实验 1B 的 `330 MiB` 扩大至 **`~700 MiB`**。

如果在 Stage 3（`v7.3.0`）再叠加 **`SSTableReader` 切 `pread + 有界 BlockCache（64–128 MiB）`**，彻底消除 `230 MiB`（随冷数据线性增长）的 `Pss_File` 全文件 `mmap` 占用：
- `1C1G` 容器稳态 `RSS` 将被永久锁死在 **`326 MiB + 128 MiB BlockCache ≈ 450–480 MiB`**（不足 `1 GiB` 的一半！）；
- 即使磁盘冷数据增长到 **`2 GiB` / `5 GiB`**，`RSS` 也不会突破 `550 MiB`，正面追平甚至优于实验 4 中 Apache Kvrocks 的 `492.5 MiB`！

---

## 4. 给 Neon 的 `--profile=compact` 定型建议（直接写入启动脚本 / Docker Entrypoint）

- **`1C1G` / `1C2G` / 小堆（`-Xmx <= 1g`）默认启用 `--profile=compact`**：
  ```bash
  export MALLOC_ARENA_MAX=2
  java -XX:+UseG1GC -Xms128m -Xmx512m \
    -XX:MaxGCPauseMillis=20 \
    -XX:MinHeapFreeRatio=15 -XX:MaxHeapFreeRatio=30 \
    -Dio.netty.allocator.type=pooled ...
  ```
- **高核大堆（`>= 4C` 且 `-Xmx >= 2g`）默认启用 `--profile=performance`**：
  ```bash
  export MALLOC_ARENA_MAX=2
  java -XX:+UseZGC -Xms512m -Xmx2g \
    -XX:+ZUncommit -XX:ZUncommitDelay=30 \
    -Dio.netty.allocator.type=pooled ...
  ```
- **极低配 1C 吞吐优先备选**：在文档中注明单核场景可切换 `-XX:+UseSerialGC` 换取约 `+10%` 吞吐与更低 `P99`（代价是多占 `~65 MiB` 内存）。
