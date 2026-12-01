# Kubernetes 生产部署指南

Phase 24 · 2026-08-11

## 1. 架构

```text
Client
  |
  v
tiering-kv-gateway (Deployment, 2 副本, :6379)
  |
  v
tiering-kv-meta (StatefulSet, 3 副本, Raft :7300)
  |
  v
tiering-kv-storage (StatefulSet, 3 副本, participant :7100)
```

## 2. 清单

`deploy/kubernetes/tiering-kv/`：

| 文件 | 内容 |
| --- | --- |
| StatefulSet.yaml | 元数据 3 副本 + 存储 3 副本（PVC + 探针） |
| Service.yaml | 元数据/存储 Headless + Gateway ClusterIP(:6379) |
| ConfigMap.yaml | tiering-kv.yaml + start.sh + regions.conf |
| Secret.yaml | admin-password / cluster-auth-token / backup-encryption-key |
| PodDisruptionBudget.yaml | 元数据/存储 minAvailable=2（保 quorum） |
| Gateway.yaml | Gateway Deployment 2 副本 |

## 3. 部署

```bash
kubectl create namespace tiering-kv
kubectl -n tiering-kv create secret generic tiering-kv-secrets \
  --from-literal=admin-password=... \
  --from-literal=cluster-auth-token=... \
  --from-literal=backup-encryption-key=...
kubectl -n tiering-kv apply -f deploy/kubernetes/tiering-kv/
```

## 4. 探针与优雅停机

- readiness：TCP 端口可连（metadata 7300 / storage 7100 / gateway 6379）；
- liveness：TCP 存活探测；容器 `terminationGracePeriodSeconds=60`；
- SIGTERM → stop accept → drain inflight → flush raft → close（ADR-0096）。

## 5. 滚动升级

1. 构建新镜像并更新 image tag；
2. StatefulSet 默认滚动：一次替换一个 Pod，PDB 保证至少 2 个副本存活；
3. 升级后等待 caught-up（`UpgradeCoordinator`，ADR-0098）；
4. 失败时升级中止，剩余副本保持 quorum。

## 6. 备份 / 恢复

- 备份：元数据快照（txn-meta.snap）+ MVCC 索引（mvcc.index）（ADR-0097）；
- 恢复：`RestoreManager.restoreMetadata` + `restoreMvcc`；
- 生产建议：定时快照 + WAL 增量重放，备份加密密钥使用 Secret。

## 7. 限制

- 清单未包含 Ingress/NLB 与持久化存储类参数，按集群环境调整
  `volumeClaimTemplates` 的 storageClassName；
- 跨 AZ 部署建议使用 topology spread constraints；
- 真实集群 e2e（kind/k3s）待 CI 环境执行。

## 8. 网络传输层调优（Epoll / `io_uring`，ADR-0379）

Tiering-KV 数据面唯一网络传输配置入口为 JVM 参数 `-Dtieringkv.transport`（不写入 `application.yaml`）：

| 参数值 | 解析策略 | 适用场景 |
| --- | --- | --- |
| `auto`（默认） | `epoll -> nio`（永不自动启用 `io_uring`） | 全部默认容器与 Kubernetes 生产集群 |
| `io_uring` | `io_uring -> epoll -> nio` | Linux 5.10+（推荐 5.15+）且显式放行 `io_uring` 的专属节点 |
| `epoll` | `epoll -> nio` | 强制 Linux 原生 Epoll |
| `nio` | `nio` | 跨平台排查或禁用 JNI 原生传输 |

### 在 Helm / Kubernetes 中启用 `io_uring` 的前置条件

1. **显式注入 JVM 参数**：在 `deploy/helm/tiering-kv/values.yaml` 的 `tieringKv.javaOpts` 追加 `-Dtieringkv.transport=io_uring`；
2. **自定义 `seccompProfile`**：containerd/Docker 默认 `RuntimeDefault` seccomp 通常会拦截 `io_uring_setup`（返回 `EPERM`）。需在节点部署包含 `io_uring_setup`、`io_uring_enter`、`io_uring_register` 白名单的自定义 seccomp profile 并在 `tieringKv.podSecurityContext.seccompProfile` 引用（`type: Localhost`）；
3. **核验 `RLIMIT_MEMLOCK`**：Linux `< 5.12` 会把 `io_uring` SQ/CQ 环形缓冲区计入 `RLIMIT_MEMLOCK`，高并发多 worker 线程场景下需确保容器/CRI 放宽 `memlock` 软硬限制（`ulimit -l`）；
4. **安全降级与线上核验**：若集群未满足上述条件，Pod 不会启动失败，将自动降级至 `epoll -> nio` 并仅打印单次结构化 `WARN`；上线后通过 `INFO server` 核查：
   - `io_transport`（`io_uring` / `epoll` / `nio`）
   - `io_transport_requested`
   - `io_transport_degraded`（`0` 正常，`1` 发生降级）
   - `io_transport_fallback_reason`（仅降级时输出）

