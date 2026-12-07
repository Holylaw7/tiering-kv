# ADR-0383：Wave 6A — 数据面 TLS/mTLS + AUTH 全链路入 Helm 与控制面 TLS 幂等引导

- **状态**：Accepted（2026-12-07）
- **关联分支**：`feat/w6-a-tls-auth-helm-bootstrap`
- **目标版本**：`v6.7.0`（方向 A：云原生端到端加密与分布式 Cluster 交付闭环）

---

## 1. 背景与缺口

截至 `v6.6.0`，Tiering-KV 单机内核（`TieringConfig` + `TieringKvServer`）已原生支持 `TIERING_PASSWORD` 与 `server.tls.*`，控制面后端（`RespClient` + `DbInstance` + `InstanceCredentialCipher`）亦已支持实例口令 AES-256-GCM 静态加密与自定义 CA TLS 校验；但在云原生 Helm 全栈交付链路上仍存在 3 处断层：

1. **Helm 数据面硬编码明文无密**：`tiering-kv-configmap.yaml` 硬编码 `server.tls.enabled: false`，缺少一等 `tieringKv.auth.*` 与 `tieringKv.tls.*` Secret/卷挂载入口；
2. **Cluster 模式 Gateway 缺失环境变量口令与 TLS 接线**：`GatewayRuntime` 仅从 `--password` 命令行参数读取口令（在容器 `ps` 易暴露）且硬编码 `ServerConfig.TlsConfig.disabled()`；
3. **控制面引导实例缺口令与 TLS/CA 同步**：`BootstrapDataInitializer` 仅写入 `name/host/port`，未同步引导口令与自定义 CA，导致 Helm 开启数据面 TLS/AUTH 后控制面首启探测失败。

---

## 2. 核心架构决策

### 2.1 `GatewayRuntime` 对称接入 `TIERING_PASSWORD` 与 TLS/mTLS
- 口令优先级：`--password` > `TIERING_PASSWORD` 环境变量（Helm 统一走 Secret → `TIERING_PASSWORD`，严禁把口令拼入命令行或 ConfigMap）。
- TLS 配置优先级：`--tls-enabled` / `--tls-cert-path` / `--tls-key-path` / `--tls-ca-path` / `--tls-require-client-auth` > 同名 `TIERING_TLS_*` 环境变量；启用时 Fail-Closed 校验 `cert-path` 与 `key-path`（开启 mTLS 时再校验 `ca-path`）必须存在且可读，否则拒绝启动。

### 2.2 控制面引导实例幂等加密同步（不冲毁人工修改）
- `ConsoleProperties.Bootstrap` 新增可选属性（默认均为 `null`）：
  - `instancePassword`（`CONSOLE_BOOTSTRAP_INSTANCE_PASSWORD`）
  - `instanceTlsEnabled`（`CONSOLE_BOOTSTRAP_INSTANCE_TLS_ENABLED`，可空 `Boolean`）
  - `instanceTlsVerifyHostname`（`CONSOLE_BOOTSTRAP_INSTANCE_TLS_VERIFY_HOSTNAME`，可空 `Boolean`）
  - `instanceTlsCaCertPath`（`CONSOLE_BOOTSTRAP_INSTANCE_TLS_CA_CERT_PATH`）
- **严格防冲毁幂等边界**：
  - 仅当对应环境变量显式提供（非空/非 null）时，才同步引导实例的对应字段；未配置时**绝不清空或覆写**管理员已在控制台手工设置的实例口令、TLS 开关或自定义 CA；
  - 引导口令经 `InstanceCredentialCipher` 加密落库，幂等比对采用解密明文比对（避免 AES-GCM 随机 IV 导致每次重启无谓写库）；
  - 引导 CA PEM 读取后须通过 `RespClient.validateCaCertPem(...)` 严格校验，文件缺失或证书损坏时 Fail-Closed 抛出 `IllegalStateException` 阻止带病启动。

### 2.3 Helm 严格 Fail-Closed 守卫与最小权限挂载
- **双 Fail-Closed 模板守卫（`tiering-kv.validateDataPlaneSecurity`）**：
  1. `tieringKv.tls.enabled=true` 且 `existingSecret` 为空 → 模板直接 `fail` 硬阻断（绝不自动签发自签证书，防止 `helm upgrade` 证书漂移打断 CA 校验）；
  2. `tieringKv.auth.enabled=true` 且 `existingSecret` 与 `password` 同时为空 → 模板直接 `fail` 硬阻断。
- **最小权限原则**：
  - 数据面（Standalone 与 Cluster Gateway）以 `defaultMode: 0440`（兼容 `fsGroup: 10001` 非 root 只读）挂载 TLS Secret；
  - `console-server` 在 `tieringKv.tls.caKey` 非空时，通过 `secret.items` **仅挂载公钥 CA（如 `ca.crt`）**，严禁把数据面私钥 `tls.key` 暴露给控制面容器；若使用公共 CA（如 Let's Encrypt），运维可将 `caKey: ""` 跳过 CA 文件挂载，直接回退 JVM 默认信任库。
- **开发默认兼容**：`tieringKv.auth.enabled` 与 `tieringKv.tls.enabled` 默认维持 `false`，保持现有快速演示与存量 values 100% 兼容。
