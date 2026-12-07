# ADR-0384: Operator 零依赖 Prometheus `/metrics`、TLS/AUTH 真集群验证与分布式 Helm E2E

- **状态**：已实施（Wave 6B / `v6.7.0`）
- **日期**：2026-12-07
- **关联 ADR**：[ADR-0322](ADR-0322-kubernetes-operator.md)、[ADR-0381](ADR-0381-helm-prod-parity-and-kind-e2e.md)、[ADR-0383](ADR-0383-helm-tls-auth-and-console-bootstrap.md)

## 背景与问题

1. **Operator 可观测盲区**：`OperatorHealthServer`（`:8088`）此前仅提供 `/healthz` 与 `/readyz`，缺少可被 Prometheus 直接抓取的调谐次数、失败数、延迟、选主状态、纳管集群数与动作计数指标；Helm Chart 中也缺少针对 Operator 的 `Service`、`ServiceMonitor` 与告警规则。
2. **`helm-kind-e2e` 尚未覆盖真实 TLS + AUTH 握手**：`Wave 6A` 已将 `tieringKv.tls.*`、`tieringKv.auth.*` 与控制面最小权限 CA 挂载引入 Helm，但必须在真实 `kind` 集群内用临时自签证书完成端到端握手、`-NOAUTH` 拒绝与 `console-server` 自定义 CA 探测闭环。
3. **Helm `mode=cluster` 未经真实 `kind` 集群验证**：`tieringKv.mode=cluster`（`meta` + `storage` + `gateway` + PDB）此前仅做静态模板渲染，缺乏真实集群安装、跨 Region 读写、Gateway 在线扩容与卸载验收。

## 决策

1. **Operator 零依赖 Prometheus 指标端点（`:8088/metrics`）**：
   - 新增 `OperatorMetrics`，以无外部依赖的 `LongAdder` / `ConcurrentHashMap` 采集：
     - `tieringkv_operator_reconcile_total{result="success|error"}`
     - `tieringkv_operator_reconcile_duration_seconds_sum` / `_count`
     - `tieringkv_operator_leader_active`（0/1）
     - `tieringkv_operator_managed_clusters`
     - `tieringkv_operator_tracked_locks`
     - `tieringkv_operator_actions_total{type="..."}`
   - 在 `OperatorHealthServer` 注册 `GET /metrics`（`Content-Type: text/plain; version=0.0.4; charset=utf-8`），并在 `TieringKVOperator.reconcileNow` 与 `runWithManagedLifecycle` 完成全链路埋点。
   - 在 Helm Chart `templates/operator.yaml` 新增 `Service`（`:8088`），在 `servicemonitor.yaml` 新增 Operator `ServiceMonitor`，在 `prometheusrule.yaml` 与 `deploy/observability/prometheus-alerts.yaml` 新增 `TieringKVOperatorReconcileErrors` 与 `TieringKVOperatorNoLeader` 告警规则；在 `scripts/kind-operator-e2e.sh` 实测抓取 `:8088/metrics`。
2. **`scripts/helm-kind-e2e.sh` 升级为真实 TLS + AUTH + 控制面 CA 探测闭环**：
   - 使用 `openssl` 动态生成带完整集群 Service SAN 与 `localhost / 127.0.0.1` 的自签 CA 与服务端证书 Secret；
   - 断言明文 TCP 失败、TLS 未认证返回 `-NOAUTH`、错误口令返回 `-WRONGPASS`、正确口令读写与 `BGSAVE` 通过；
   - 断言 `console-server` 容器内仅存在 `/etc/tiering-kv/tls/ca.crt` 而无 `tls.key`，且 `POST /api/v1/instances/{id}/probe` 返回 `UP`（附带真实数据面版本号）。
3. **新增分布式 `mode=cluster` 独立并行 CI Job（`helm-cluster-kind-e2e`）**：
   - 新增 `scripts/helm-cluster-kind-e2e.sh` 并以独立并行 Job 接入 `.github/workflows/transaction-e2e.yml`（总 CI 23/23）；
   - 为适配 2-vCPU Runner，采用 `metadataReplicas=3`、`storageReplicas=2`、`gatewayReplicas=1`、`persistence.enabled=false` 与紧缩 JVM 堆（`-XX:+UseSerialGC -Xms64m -Xmx160m`），同时开启 Gateway TLS + AUTH；
   - 实测 PDB 生效、跨 Region 20 键 `SET/GET/DBSIZE/BGSAVE/INFO cluster`、`helm upgrade --wait` 在线扩容 `gatewayReplicas=2` 后全量数据可读与 `helm uninstall --wait` 清理。

## 验证

- 单元测试：`OperatorMetricsAndHealthServerTest`、`Wave6BOperatorAndClusterE2eFalsificationTest`；
- 静态门禁：`helm-and-observability-lint` 校验 Operator `Service`、`ServiceMonitor`、2 条新告警及 `prometheus-alerts.yaml`；
- 真实集群 E2E：`operator-kind-e2e`（抓取 `:8088/metrics`）、`helm-kind-e2e`（真实 TLS + AUTH + 控制面 CA probe）与 `helm-cluster-kind-e2e`（分布式 `mode=cluster` 全生命周期）。
