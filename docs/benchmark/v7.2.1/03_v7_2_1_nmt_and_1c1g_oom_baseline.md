# Tiering-KV v7.2.1 NMT 原生内存解剖与 1C1G cgroup 极限摸底报告（Report 03）

- **文档编号**：`03-v7.2.1-nmt-and-1c1g-oom-baseline.md`
- **记录日期**：2026-12-17
- **测试版本**：`v7.2.1`（`main @ 71dedfa6`）
- **核心结论**：
  1. **实验 1A（NMT 解剖）**：Java 25 纯语言固定税仅 **`~87 MB`**（占总 RSS 仅 `3.4%`）；总 RSS `2,576 MiB` 中高达 **`83.9%`（`2,152 MiB`）** 是可优化的“虚胖”（ZGC 吃满 `-Xmx1536m` 不归还 + 冷层 SSTable 全量 `mmap` `616 MiB`），另有 `~242 MiB` 为 glibc 多 Arena 匿名内存残留。
  2. **实验 1B（`1C1G` cgroup v2 硬限摸底）**：在 `MemoryMax=1G / MemorySwapMax=0 / CPUQuota=100%`（`-Xms256m -Xmx512m --mem-limit-mb 128`）下，进程全程 `0` OOMKill、`0` 错 `0` 损坏，但在 **`cold = 363 MiB`（`t=135s`）处撞上精确的 cgroup 页缓存颠簸悬崖**：吞吐暴跌 **94%**（`25K–29K → 1.0K–2.6K ops/s`），`P99` 飙升 **150×**（`0.65 ms → 67–128 ms`）。
- **安全声明**：本文档已脱敏，不含任何服务器 IP、SSH 别名或私钥。

## 1. 实验 1A：NMT + Linux `smaps_rollup` + `pmap` 精确内存解剖

采样点：`t=180s` 附近（`--mem-limit-mb 256 --xms 1g --xmx 1536m --keys 200000`），实测总进程 `Rss = 2,637,520 kB`（`2,575.7 MiB`），`Pss = 2,625,363 kB`（`2,563.8 MiB`）。

| 内存去向 | 实测占用 | 占总 RSS 比例 | 核验数据与根因 |
| :--- | :---: | :---: | :--- |
| **Java 堆（ZGC `Pss_Shmem`）** | **`1,536 MiB`** | **59.9%** | `jcmd` 确认 `Java Heap committed=1536MB (at peak)`；ZGC 经 `memfd/shmem` 吃满 `-Xmx1536m` 未归还（同期热数据仅 `189 MiB`） |
| **冷层 SSTable 全量 `mmap`（`Pss_File`）** | **`616 MiB`** | **24.0%** | `pmap -x` 确认 `00000001/04/07.sst` 三张文件各占 `205 MiB`（`r--s-` 全驻留），占 `Pss_File`（`630.4 MiB`）的 98% |
| **glibc malloc 多 Arena 残留（`Pss_Anon` 差额）** | **`~242 MiB`** | **9.4%** | `Pss_Anon = 397.5 MiB`，但 `jcmd` 非堆总提交仅 `155 MB`；差额主要来自 `Compiler (peak 68MB)` + `Arena Chunk (peak 78MB)` 等峰值释放后 glibc 未归还 OS |
| **Netty Direct（`Other`）** | **`62 MiB`** | **2.4%** | `jcmd Other committed=62MB`，4C 下池化堆外缓冲 |
| **JVM 纯语言固定税** | **`~87 MiB`** | **3.4%** | Metaspace `18 MB` + GC `26 MB` + Code `15 MB` + CDS `14 MB` + Thread(47) `4 MB` + Class/Symbol/Internal/NMT `10 MB` |

### 实验 1A 直接推导出的零猜想减脂配方

1. 收紧堆上限至 `-Xmx384m–512m`（配合 G1GC 定期归还或 ZGC `-XX:ZUncommitDelay=15`）→ 预期立省 **`~1,000 MiB`**。
2. `SSTableReader` 引入 `--cold-io-mode=pread` + 定额 `BlockCache`（如 `64–128 MiB`）→ 预期立省 **`500–1,500+ MiB`**，彻底打破 RSS 随冷层 1:1 增长。
3. 启动脚本注入环境变量 **`MALLOC_ARENA_MAX=2`**（零代码改动）→ 预期回收 `100–200 MiB` glibc 匿名内存残留。

## 2. 实验 1B：`1C1G` cgroup v2 硬限摸底（`MemoryMax=1G / Swap=0 / CPU=100%`）

测试配置：仅将 `tiering-server` 进程置于 `systemd-run --scope -p MemoryMax=1G -p MemorySwapMax=0 -p CPUQuota=100%`（与 Docker `--cpus=1 --memory=1g --memory-swap=1g` 同底层 cgroup v2 机制），JVM 参数 `-Xms256m -Xmx512m`，`--mem-limit-mb 128`，`--keys 200000`，`--duration 5m`，`--sample-interval 15`。

| 时刻 | `rss` | `direct` | `mem` | `sst` / `cold` | `comp` | `ops/s` | `P99` | 状态解读 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| `t=15s` | `312 MiB` | `11 MiB` | `84 MiB` | `0` / `0 MiB` | `0` | `35,250.3` | `0.561 ms` | 纯热写入，1 核轻松跑 35K |
| `t=45s` | `784 MiB` | **`18 MiB`** | `97 MiB` | `2` / `102 MiB` | `0` | `29,386.3` | `0.585 ms` | 1 核下 Netty `direct` 自动缩至 `18 MiB` |
| `t=90s` | `990 MiB` | `18 MiB` | `67 MiB` | `1` / `158 MiB` | `1` | `25,332.6` | `0.653 ms` | 首轮合并完成，仍在安全区 |
| `t=120s` | `945 MiB` | `18 MiB` | `93 MiB` | `4` / `260 MiB` | `1` | `22,294.7` | `0.688 ms` | 临界前最后稳态 |
| **`t=135s`** | **`957→1,013 MiB`** | `18 MiB` | `15→26 MiB` | **`7` / `363 MiB`** | `1` | **`1,991→1,337`** | **`78.2→100.0 ms`** | **撞穿 1GiB cgroup 墙，触发页缓存颠簸雪崩** |
| `t=165s..300s` | `982–1,018 MiB` | `18 MiB` | `36→94 MiB` | `7` / `363 MiB` | `1` | **`1,003–3,972`** | **`39.5–128.0 ms`** | 持续 2 分 45 秒剧烈颠簸，但零报错、零 OOM |

- **最终校验**：`SOAK_TEST_PASSED`，`totalOps=3,000,999`，`FINAL_VERIFY OK`（`checked=128,906`，`errors=0`，`corruptions=0`），`dmesg` 中 **`0` 条 OOM Kill**。

### 为什么没被 OOM Kill，反而性能崩了 94%？

1. **匿名内存不可回收底座**：`-Xmx512m`（ZGC `shmem`）+ JVM 与 glibc 匿名内存（`~180 MiB`）≈ **`690 MiB`** 不可回收内存，在 `1,024 MiB` cgroup 配额里仅给所有文件页缓存（`.sst` mmap + JAR 代码页 + 共享库 + WAL）留下约 **`330 MiB`** 空间。
2. **颠簸临界点精确命中 `cold = 363 MiB`**：冷层一超过 `330 MiB`，全文件 `mmap` 每次随机冷读都会触发 Linux 内核同步 cgroup 回收与 Major Page Fault，甚至反复换出又换入热 SSTable 页和可执行代码页，导致 **吞吐跌去 94%（`25K → 1.5K`）、P99 暴涨 150 倍（`0.65 ms → 128 ms`）**。
3. **对 Stage 3 的直接指导**：仅靠 `pread` 还不够，必须配合 **可控 `BlockCache` + `MALLOC_ARENA_MAX=2` + 较小 `-Xmx`（或 Slab 堆外化）+ 对冷写文件周期性提示内核不常驻页缓存（如 `fadvise DONTNEED` / 有界缓存）**，才能保证在 `1C1G` 下写入 `1.5–2.0 GiB` 冷数据时彻底消灭 cgroup 页缓存颠簸。
