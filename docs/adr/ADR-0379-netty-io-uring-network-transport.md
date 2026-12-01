# ADR-0379：Wave 4 K2-a — Netty `io_uring` 原生网络传输层（仅网络侧，保守安全降级）

> **状态**：Accepted（已实施）  
> **日期**：2026-12-01  
> **关联**：B1 Epoll/NIO 网络传输（`NettyTransportFactory`）、Wave 4 K2-a

---

## 1. 背景与范围边界

Tiering-KV 在 B1 阶段通过 `netty-transport-native-epoll:4.1.137.Final` 在 Linux 环境下自动启用了原生 Epoll 传输。对于 Linux 5.10+ 且内核策略放行 `io_uring` 的高性能物理机 / 专属节点，Netty `io_uring` 传输可进一步降低高频短连接与深流水线场景的系统调用开销。

为控制内核复杂度与容器兼容性风险，本 ADR 严格划定边界：

1. **仅改网络层，零触碰 `tiering-storage`**：改动范围严格收敛在根 `pom.xml`、`tiering-server`（`NettyTransportFactory`、`TieringKvServer`、`ServerInfoProvider`、`Main`）及 Helm/Kubernetes 部署文档，不耦合盘侧 FFM/`io_uring` 实验代码。
2. **唯一配置入口 `-Dtieringkv.transport`**：`io_uring` 强绑定宿主机内核版本、容器 `seccompProfile` 与 `RLIMIT_MEMLOCK`，属于部署/基础设施层参数，**不向 `config/application.yaml` 新增 `server.transport`**，避免与 JVM 参数优先级缠绕或误导为可热更新业务配置。

---

## 2. 依赖选型与 Netty BOM 版本锁死

1. **构件版本**：Netty 4.1 体系最新稳定 `io_uring` 构件为 `io.netty.incubator:netty-incubator-transport-native-io_uring:0.0.26.Final`，提供 `linux-x86_64` 与 `linux-aarch_64` 双架构原生 classifier（自身 0 CVE）。
2. **防传递版本漂移**：`netty-incubator-transport-parent-io_uring:0.0.26.Final` 默认声明 `<netty.version>4.1.116.Final</netty.version>`。为防止 `netty-incubator-transport-classes-io_uring` 传递引入旧版 Netty 引发版本漂移或 Trivy 漏洞告警，在根 `pom.xml` 的 `<dependencyManagement>` 中导入 **`io.netty:netty-bom:4.1.137.Final`**（`type=pom`, `scope=import`），将全仓库 `io.netty:*` 构件严格锁死在 `4.1.137.Final`。
3. **运行期二进制兼容验证**：在单测与 Linux CI 中真实触发 `IOUring.isAvailable()`、`IOUring.unavailabilityCause()` 及 `-Dtieringkv.transport=io_uring` 服务端启停与 Pipeline 流量，验证 `0.0.26.Final` 与 `4.1.137.Final` 间零 `NoSuchMethodError` / `NoClassDefFoundError` / JNI 崩溃。

---

## 3. 保守默认与两级安全降级状态机

| `-Dtieringkv.transport` | 解析优先级 | 降级与告警行为 |
| --- | --- | --- |
| `auto`（缺省/空值） | **`epoll -> nio`**（永不隐式启用 `io_uring`） | Windows/macOS 或无 Epoll 静默回退 `nio`，`io_transport_degraded=0` |
| `io_uring`（别名 `iouring` / `uring`） | **`io_uring -> epoll -> nio`** | 探测不可用（如内核 `< 5.10`、容器 `seccomp` 返回 `EPERM`/`ENOSYS`、Windows/macOS）或 `IOUringEventLoopGroup` 初始化失败（如 `RLIMIT_MEMLOCK` 不足）时，释放半初始化资源并自动回退 `epoll -> nio`，**仅输出单次结构化 `WARN`**（含 `requested` / `resolved` / `os` / `arch` / `reason`） |
| `epoll` | `epoll -> nio` | 不可用或初始化失败时回退 `nio` 并输出单次结构化 `WARN` |
| `nio` | `nio` | 强制 Java NIO，`io_transport_degraded=0` |
| 未知值 | 按 `auto`（`epoll -> nio`） | 输出单次结构化 `WARN` 并标记 `io_transport_degraded=1` |

`TieringKvServer.start()` 通过 `NettyTransportFactory.openServerTransport(1, 0)` 一次性构建 `bossGroup` / `workerGroup` / `serverChannelClass`，若运行期发生第二级初始化降级，同步回写至运行态解析结果，保证 `INFO # Server` 与实际监听通道完全一致。

---

## 4. 可观测性与部署前置条件契约

### 4.1 `INFO # Server` 字段契约

- `io_transport:<io_uring|epoll|nio>`：当前实际生效的传输层；
- `io_transport_requested:<auto|io_uring|epoll|nio|...>`：规范化后的请求模式；
- `io_transport_degraded:<0|1>`：是否发生显式请求降级；
- `io_transport_fallback_reason:<single-line-reason>`：仅当 `io_transport_degraded=1` 时输出的单行脱敏原因（无换行、截断至 180 字符）。

启动日志同步输出 `Tiering-KV listening on <port> (io_transport=..., requested=...)`。

### 4.2 容器与 Kubernetes 部署前置条件

Helm Chart 默认保持保守 `auto`（`epoll -> nio`），零破坏默认 `RuntimeDefault` seccomp。如需在受控节点显式开启 `-Dtieringkv.transport=io_uring`，需同时满足：

1. **Linux 内核**：`>= 5.10`（建议 `>= 5.15+`，以降低 memlock 计费压力并获得更稳定的内核修复）；
2. **`seccompProfile`**：Docker/K8s 默认 `RuntimeDefault` 通常拦截 `io_uring_setup`（返回 `EPERM`）；需配置允许 `io_uring_setup`、`io_uring_enter`、`io_uring_register` 系统调用的自定义 `Localhost` seccomp profile（未放行时不会阻塞启动，将自动安全降级至 `epoll`）；
3. **`RLIMIT_MEMLOCK`**：内核 `< 5.12` 会将 `io_uring` 环缓冲区计入 `RLIMIT_MEMLOCK`；高 worker 线程数部署需确认容器/节点 `ulimit -l` 充足（不足时同样自动安全降级至 `epoll -> nio`）。
