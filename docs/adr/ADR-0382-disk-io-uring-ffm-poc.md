# ADR-0382：Wave 5B-1（K2-b）盘侧 `io_uring`（Java FFM）PoC 架构评估与 `NO-GO` 裁定

- **状态**：Rejected / NO-GO for `v6.6.0`（2026-12-06，留作 `v7.0` 前置基线）
- **关联**：`ADR-0378`（Wave 4 K2-a Netty 网络层 `io_uring` 传输）、`docs/benchmark/v6.6.0-disk-iouring-poc-report.md`
- **目标版本**：`v6.6.0`（PoC 验证并关闭，不合入 `tiering-storage` 生产代码）

---

## 1. 背景与评估目标

在 `v6.5.0` 完成 16 分片 WAL + 堆外直写 + 预分配 + `fdatasync`、并在 Wave 4 K2-a（`ADR-0378`）落地网络层 Netty `io_uring` 之后，Wave 5B-1 立项评估将 Linux `io_uring` 引入 WAL 盘侧写路径（作为 `LogSegment` 的透明替代后端，零第三方 native 依赖，纯 Java FFM 绑定 `SYS_io_uring_setup` / `SYS_io_uring_enter`）。

为避免无收益地向 `tiering-storage` 引入原生内存与系统调用维护面，立项前设定**硬性 Go/No-Go 门禁**：
1. 相同硬件、预分配段文件与落盘语义下，`WAL ALWAYS` 吞吐较现行 NIO `FileChannel` 提升 **`>= +15%`** 或 **P99 延迟下降 `>= 20%`**；
2. 零外部 `.so`/Maven 依赖、零堆外内存/FD 泄漏、容器 Seccomp `EPERM`/`ENOSYS` 下两阶段自动回退 `nio`；
3. 不破坏项目 **JDK 21 LTS** 编译与运行体验（不得强迫用户开启 `--enable-preview`）。

---

## 2. 真实 Linux `ext4` 受控实验与核心发现

在真实 Linux `6.18.33.2-microsoft-standard-WSL2 x86_64`（`Seccomp: 0`、真实 `ext4 /dev/sdd data=ordered`、OpenJDK 25 正式 FFM）构建零依赖纯 Java FFM `io_uring` 基准（覆盖 `IOSQE_IO_LINK(WRITE+FDATASYNC)`、单 SQE `WRITE(RWF_DSYNC)`、16 分片单次 `io_uring_enter` 合批、64 KiB `EVERY_SEC` 暂存写，以及 `O_DIRECT` 控制变量隔离对照），完整数据见 [v6.6.0-disk-iouring-poc-report.md](../benchmark/v6.6.0-disk-iouring-poc-report.md)。

| 工作负载（预清零预分配 `ext4`） | NIO `FileChannel` 基线 | FFM `io_uring`（缓冲态） | FFM `io_uring`（`O_DIRECT + RWF_DSYNC`） | 结论 |
| :--- | :--- | :--- | :--- | :--- |
| 单分片 `ALWAYS` 4 KiB（3 轮中位） | **2,715 ops/s**（P50 335 µs / P99 958 µs） | `LINK`: 2,252 ops/s（**-17.1%**）<br>`RWF_DSYNC`: 2,468 ops/s（**-9.1%**） | 2,544–2,679 ops/s（`+6.9%~+10.4%`）<br>P99 903–1,114 µs | **未达门槛** |
| 16 分片 `ALWAYS` 16×4 KiB | 缓冲 16 线程：526 rounds/s<br>对照 `O_DIRECT` 16 线程：507 rounds/s | 1 次 syscall 合批：504–506 rounds/s（**-3.8%~-4.2%**） | 1 次 syscall 16 SQE 同批提交：<br>**1,370–1,594 rounds/s（+170%~+214% / 2.6×–3.1×）**，P50 **-65%** | **仅跨分片集中提交 + `O_DIRECT` 达标** |
| 单分片 `EVERY_SEC` 64 KiB（3 轮中位） | **51,879 ops/s**（P50 **5.5 µs**） | 21,671 ops/s（**-58.2%**，P50 30.5 µs） | 不适用（缓冲页缓存路径最优） | **严重退化** |

---

## 3. 决策：正式裁定 `v6.6.0 NO-GO`

基于上述三项硬阻断事实，正式裁定 **`K2-b` 在 `v6.6.0` 判定 `NO-GO`**，不向 `tiering-storage` 合入任何盘侧 `io_uring` FFM 实现：

1. **透明替换 `LogSegment` 在默认缓冲态是负优化**：在 `ext4` 缓冲写路径（Tiering-KV 默认 `ioMode=AUTO`），Linux `io_uring` 遇到 `fdatasync` 或非 `IOCB_NOWAIT` 缓冲写会卸载到 `io-wq` 内核工作线程，带来额外 50–80 µs 唤醒上下文切换，致使单分片 `ALWAYS` 退化 `9%–17%`、`EVERY_SEC` 64 KiB 退化 `58%`。
2. **真正的 `2.6×–3.1×` 收益需要架构级重构**：控制变量实验（`4b` vs `4c`）证明，单纯将 16 线程 NIO 切到 `O_DIRECT` 仍停留在 `507 rounds/s`，只有 **16 分片共享集中式 `io_uring` 提交环 + 强制 `O_DIRECT + RWF_DSYNC`** 才能单次入队 16 路 BIO（QD=16）并合并设备刷盘屏障。这要求将 `WALManager` 现行“分片独立线程刷盘”模型改造为跨分片集中 I/O 提交线程，超出 `v6.6.0` 稳定化演进范围。
3. **JDK 21 LTS FFM 预览硬约束**：Tiering-KV 当前基线为 **JDK 21**（`<release>21</release>`），`java.lang.foreign` FFM 仍处于 **JEP 442 Third Preview**（JDK 22 / JEP 454 才定稿）。在 JDK 21 强行引入 FFM 会迫使全链路编译、测试、容器镜像和生产启动命令附加 `--enable-preview`，违背零侵入生产可用原则。

---

## 4. `v7.0` 演进重启条件

仅当以下两项前置条件同时满足时，方在 `v7.0` 重新立项盘侧 `io_uring`：
1. 项目主线基线升级至 **JDK 25 LTS**（FFM API 正式定稿，零 `--enable-preview`）；
2. 在 `WALManager` 引入可选的 **跨分片集中式 `O_DIRECT + RWF_DSYNC` `io_uring` Group-Commit 提交环**（仅面向 `WAL ALWAYS + ioMode=DIRECT` 高持久性多核写场景，`EVERY_SEC`/`NO` 继续保留 NIO 页缓存直写），并保持容器 Seccomp 环境下向 NIO 透明回退。
