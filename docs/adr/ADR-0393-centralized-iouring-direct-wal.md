# ADR-0393: 跨分片集中式 `O_DIRECT` `io_uring` WAL 提交环（纯 Java 25 FFM，零第三方依赖）

- **状态**：已采纳（Wave 9B / `v7.0.0` Phase 2）
- **前置**：[ADR-0392](ADR-0392-jdk25-lts-baseline-and-compact-headers.md)（JDK 25 LTS 底座）、[ADR-0382](ADR-0382-disk-io-uring-ffm-poc.md)（`v6.6.0` Experiment `4b` 实证依据）
- **基准报告**：[v7.0.0-iouring-wal-benchmark-report.md](../benchmark/v7.0.0-iouring-wal-benchmark-report.md)

---

## 1. 背景与核心洞察

[ADR-0382](ADR-0382-disk-io-uring-ffm-poc.md) 的控制变量隔离实验（Experiment `4a`/`4b`/`4c`）证明：
- 缓冲态 `io_uring` 写会回退至内核 `io-wq` 线程池，反慢于标准 NIO `FileChannel`；
- 仅开启 `O_DIRECT`（16 线程 NIO `ExtendedOpenOption.DIRECT + DSYNC`）同样无加速；
- **唯有“跨分片集中式提交环 + `O_DIRECT` + 单 SQE `IORING_OP_WRITE(RWF_DSYNC)`”组合**，在单次 `io_uring_enter` 系统调用内向 NVMe 并发下发多路异步 BIO 并合并设备刷盘，在真实 Linux `ext4` 上达到 `2.6×–3.3×` 吞吐跃升与 `60%+` P50 延迟下降。

在 Phase 1（[ADR-0392](ADR-0392-jdk25-lts-baseline-and-compact-headers.md)）完成 JDK 25 LTS 跃迁后，`java.lang.foreign.*`（FFM API）已为标准正式 API（零 `--enable-preview`、零 `.so`/JNI 第三方原生依赖）。本 ADR 将该架构以显式 Opt-in 模式（`wal.io-mode: io_uring_direct`）正式合入 `tiering-storage`。

---

## 2. 架构与三条硬边界

### 2.1 显式 Opt-in 与双架构（`amd64` + `arm64`）ABI 适配

- 默认配置保持 `wal.io-mode: auto`（稳定走预分配 NIO `FileChannel`），不改变存量用户默认行为；
- 显式配置 `wal.io-mode: io_uring_direct`（同时兼容 `io-uring-direct`）时启用集中提交环；
- 内核系统调用与打开标志按架构显式表驱动，杜绝将 x86 常量硬编码到 ARM64：

| 常量 / 系统调用 | `linux/amd64` (`x86_64`) | `linux/aarch64` (`arm64`) |
| :--- | :--- | :--- |
| `SYS_io_uring_setup` | `425` | `425` |
| `SYS_io_uring_enter` | `426` | `426` |
| `SYS_openat` | `257` | `56` |
| `SYS_close` | `3` | `57` |
| `O_DIRECT` | **`0x4000`** | **`0x10000`** |
| `RWF_DSYNC` / `IORING_OP_WRITE` / `IORING_OP_FSYNC` | `0x2` / `23` / `3` | `0x2` / `23` / `3` |

- SQ/CQ 共享环索引同步统一采用 `VarHandle.getAcquire` / `setRelease`，确保在弱内存序 `aarch64` 平台具备完整硬件内存屏障语义。

### 2.2 两级启动探针与全自动无感降级

`WALManager` 初始化阶段由 `IoUringWalSubmitter.tryCreate(directory, shardCount)` 执行严格两级探测：
1. **Level 1（OS / 架构 / Native 权限 / 内核环初始化）**：依次校验 Linux OS（`non_linux_os`）、`amd64`/`aarch64` 架构（`unsupported_arch`）、FFM `--enable-native-access` 许可（`native_access_denied`）、`io_uring_setup` 返回码（`ENOSYS -> kernel_enosys`、`EPERM/EACCES -> seccomp_eperm`、`ENOMEM -> memlock_enomem`）及 `mmap`（`ring_init_failed`）。
2. **Level 2（真实目标文件系统 4 KiB `O_DIRECT + RWF_DSYNC` 探针写）**：在 WAL 目标目录创建临时探针文件 `.wal-iouring-probe-*`，执行真实 4 KiB 对齐 `O_DIRECT` `IORING_OP_WRITE(RWF_DSYNC)` 提交并回收 CQE，随后立即关闭并删除。若目标文件系统为 `tmpfs`、9p、OverlayFS 或 FUSE 导致 `EINVAL`/`EOPNOTSUPP`，立即释放环映射与 `Arena` 资源，归类为 `fs_direct_unsupported`。
3. 任意探测失败时：完整回收 FD / `mmap` / `Arena`，打印**单条结构化 `WARN` 日志**，自动无感降级为标准 NIO `FileChannel`，绝不阻断节点启动。

### 2.3 零锁 `L6` 叶层提交环、4 KiB 对齐与全链路兼容性

- **7 层无环锁序保持不变**：`L1 -> L2 -> L3 -> L4 -> L5a(WALShard.ioLock) -> L5b(WALShard.shardLock) -> L6(tiering-wal-iouring-ring 零 Java 锁叶层)`：
  - 每个 `WALShard` 在执行写盘与段轮转/关闭（`rotate`/`close`）期间均持有自身 `L5a`，确保在途 SQE 指向的 `directFd` 与 4 KiB 对齐 `Arena` 暂存段绝不会被并发关闭；
  - `L3` 一致快照写屏障（`P1-07`）零磁盘 I/O 与 FIFO 排空路径完全不动；
  - 提交环线程 `tiering-wal-iouring-ring` 位于叶层 `L6`，不获取任何 Java 锁，通过无锁 MPSC 队列聚合多路分片 SQE 并单次调用 `io_uring_enter(ringFd, N, N, IORING_ENTER_GETEVENTS)` 批量提交与收割 CQE。
- **反永久挂起（Anti-Hang）防线**：
  - `tiering-wal-iouring-ring` 线程主循环外层包裹 `try/catch(Throwable)/finally`，无论正常 `close()` 还是异常退出，均在 `finally` 中标记关闭、将全部在途 `inflight[]` 与 MPSC 队列中的待处理 `IoTask` 统一标记失败并调用 `LockSupport.unpark(waiter)`；
  - 提交方在 `offer` 后二次复检关闭状态并使用有限 `parkNanos` 安全唤醒兜底，从数学上杜绝任何分片线程永久阻塞。
- **WAL 落盘格式 100% 不变**：
  - 复用既有 4 MiB 预分配清零段文件 + 4 KiB 尾页覆写（`tailPage`）+ 末尾零填充哨兵机制；
  - 100% 兼容 `WALReader`（`zeroTailReached`）、CRC32C、`LogSegment.findLogicalEnd`、`WalArchiver.inspectSealedSegment`（零尾剥离上传）与跨 Region S3 PITR。
- **策略语义对齐**：
  - `FsyncPolicy.ALWAYS`：直接走单 SQE `IORING_OP_WRITE(RWF_DSYNC)` 原子落盘（零额外 `FSYNC` 系统调用）；
  - `FsyncPolicy.EVERY_SEC` / `NO`：写阶段提交 `IORING_OP_WRITE(rw_flags=0)`，定时或显式刷盘提交 `IORING_OP_FSYNC(IORING_FSYNC_DATASYNC)`，段轮转前提交 `IORING_OP_FSYNC(flags=0)` 完整元数据刷盘。

---

## 3. 可观测性契约

- **`INFO persistence`**（向后兼容保留 `wal_io_backend`）：
  - `wal_io_mode_configured`（`auto` / `nio` / `direct` / `io_uring_direct`）
  - `wal_io_mode_active`（`nio` / `direct` / `io_uring_direct`）
  - `wal_io_fallback_reason`（`none` 或精确降级原因码）
  - `wal_iouring_submissions_total`、`wal_iouring_sqes_total`、`wal_iouring_avg_batch_size`、`wal_iouring_ring_depth`
- **Prometheus `/metrics`**：
  - `tieringkv_wal_iouring_active`、`tieringkv_wal_iouring_submissions_total`、`tieringkv_wal_iouring_sqes_total`、`tieringkv_wal_iouring_ring_depth`
