# ADR-0380：Wave 4 U2 — 多 Kubernetes 集群联邦（Multi-K8s Federation）

> **状态**：Accepted（已实施）  
> **日期**：2026-12-01  
> **关联**：v6.2.0 C2 单集群 K8s Operator 桥接（`K8sOperatorBridgeService`）、Wave 1 S1 `OutboundUrlGuard`、M3-B3 `InstanceCredentialCipher`、Flyway `V15__k8s_federation_targets.sql`

---

## 1. 背景与目标

控制面在 v6.2.0 C2 通过纯 JDK 21 `HttpClient` 打通了单套 Kubernetes 集群的 `TieringKVCluster` CR 管理，但存在三项局限：
1. 只能通过环境变量绑定单一 K8s 集群，无法统一纳管多地域 / 多环境（prod / staging / 灾备）集群；
2. 既有实现每次请求都新建 `HttpClient` 且未关闭，缺少按目标隔离的连接与 TLS 上下文缓存管理；
3. 缺少面向内网 K8s API Server 的专用出站 SSRF 防护与数据库加密凭据台账。

Wave 4 U2 在**零新增外部 K8s SDK（不引入 Fabric8 / Jackson 2）**前提下，补齐多 K8s 集群联邦闭环。

---

## 2. 核心设计决策

### 2.1 数据库模型（Flyway `V15__k8s_federation_targets.sql`）

新增 `k8s_federation_target` 表（严格兼容 MySQL 8 与 H2 `MODE=MySQL`），包含：
- `target_key`（`UNIQUE KEY uk_k8s_target_key`，DNS 标签格式，硬禁止保留关键字 `default`）；
- `display_name`、`region`、`environment`、`api_server`、`namespace`、`enabled`；
- `encrypted_token`（复用 `InstanceCredentialCipher` 的 AES-256-GCM `enc:v1:` 静态加密存储）；
- `ca_cert_pem`（可选 X.509 PEM，最大 64 KB，入库前经 `CertificateFactory("X.509")` 强校验）。

### 2.2 方案 A（DB 为唯一权威）与老路由 Fail-Closed 兼容规则

- **库空零迁移兼容**：当 `k8s_federation_target` 表为空且 `CONSOLE_K8S_ENABLED=true` 时，自动暴露只读环境变量目标 `default`（`source=ENV`, `readOnly=true`）；一旦管理员在 DB 中录入联邦目标，以 DB 为唯一权威清单，不再出现无法删除的幽灵 `default` 项。
- **老路由写操作 Fail-Closed**：保留 `/api/v1/cluster/k8s/clusters/{name}/(scale|upgrade|backup)` 并支持可选 `?targetKey=`；省略 `targetKey` 时按如下确定性规则解析：
  1. 若库空且 `CONSOLE_K8S_ENABLED=true`：路由至只读 `default`；
  2. 若库非空且全库仅存在 **1 个**已启用目标：路由至该唯一目标；
  3. 若库非空且存在 **>= 2 个**已启用目标：**直接返回 `400 Bad Request` 要求显式指定 `targetKey`**，绝不在写操作上盲猜集群。
- **目标限定无冲突路由**：新增 `/api/v1/cluster/k8s/targets/{targetKey}/clusters/{name}/(scale|upgrade|backup)`，彻底消除跨集群同名 `TieringKVCluster` CR 冲突。

### 2.3 面向 VPC 内网 K8s API Server 的专用 SSRF 防护（`K8sEndpointGuard`）

不直接复用面向公网 Webhook 的全私网封禁策略，而是为 K8s 联邦出站提供独立防护策略：
- **强制 HTTPS**：默认仅放行 `https://`（仅在显式开启 `console.kubernetes.allow-insecure-http=true` 时允许 `http://`），拒绝内嵌 `userinfo`、控制字符与冗余 query/fragment；
- **硬拦截云元数据与环回**：始终拦截 `169.254.0.0/16`、`100.100.100.200/32`、`fe80::/10`、NAT64/6to4/Teredo/IPv4-mapped IPv6、元数据主机名（`metadata.google.internal` 等）、未指定/多播/保留段及环回地址（`127.0.0.0/8`、`::1`、`localhost`，仅单测开关 `allow-loopback=true` 可放行环回）；
- **默认放行 RFC1918 VPC 私网与集群内 DNS**：默认允许 `10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`fc00::/7` 与集群内域名（如 `kubernetes.default.svc`），并支持可选 `console.kubernetes.allowed-api-cidrs` 进一步收窄；
- **防 DNS Rebinding 与 3xx 跳转绕过**：注册期预检 + 每次出站请求前 fail-closed 校验全部解析 A/AAAA 记录；所有 `HttpClient` 强制锁定 `HttpClient.Redirect.NEVER`。

### 2.4 凭据脱敏、`K8sTargetClientCache` 缓存生命周期与 RBAC

- 目标 CRUD（`POST`/`PUT`/`DELETE /api/v1/cluster/k8s/targets*`）与连通性探测（`POST /api/v1/cluster/k8s/targets/{targetKey}/test`）**严格限定 `ADMIN` 角色**；`GET /api/v1/cluster/k8s/targets` 仅返回脱敏元信息（`hasToken` / `hasCustomCa`），全链路（DTO / 错误响应 / 审计日志）零明文 Token 泄露。
- 更新目标时 `bearerToken` / `caCertPem` 留空保留原值（支持 `clearCaCert=true` 恢复系统信任库）。
- `K8sTargetClientCache` 按 `targetKey` 隔离缓存 `HttpClient` 与 `SSLContext`，在目标更新、禁用或删除时**立刻调用 `evict(targetKey)` 关闭并清理旧客户端**，`@PreDestroy` 全量释放。

### 2.5 有界并发扇出与局部故障隔离

- 聚合列表通过独立有界守护线程池（`core=2, max=8, queue=32`）并发扇出至全部已启用目标，单目标默认超时 `4s`（`console.kubernetes.fanout-timeout-ms=4000`）；
- 单目标超时、连接失败、401/403 或 5xx 局部降级为 `reachable=false` 并返回脱敏 `error` 与 `latencyMs`，其余健康目标照常返回完整集群清单与操作能力。

---

## 3. 前端联邦视图（`console-web`）

在 `TopologyView.vue` 中接入模块化组件 `K8sFederationPanel.vue` 与 `K8sTargetDialog.vue`：
- 顶部联邦目标健康栏展示各目标在线状态、延迟、集群数与局部不可达原因，支持一键筛选；
- `ADMIN` 可新增/编辑/启停/删除联邦目标并执行一键连通性探测；只读环境变量 `default` 目标隐藏编辑/删除入口；
- 集群表新增「联邦目标 / 区域」列，扩缩容、滚动升级与按需备份统一路由至 `/api/v1/cluster/k8s/targets/{targetKey}/clusters/{name}/...`。
