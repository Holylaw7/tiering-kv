# ADR-0389: 控制面零明文落库 API Key、默认拒绝细粒度 Scope 拦截与审计留痕

- 状态：Accepted（Wave 8A / `v6.9.0`）
- 关联：`ADR-0383`（数据面 TLS/AUTH 与安全边界）、`ADR-0374`（JWT 状态缓存与即时吊销）

## 背景

`console-server` 既有认证体系仅面向人类用户的短期 HS256 JWT，且 RBAC 只有 `ADMIN`/`OPS`/`VIEWER` 三级粗粒度角色；与此同时，大量读接口（如 `GET /api/v1/keys/detail`、`GET /api/v1/backups`）未加 `@PreAuthorize`，Prometheus 抓取 `/actuator/prometheus` 甚至被迫挂载全权 `ADMIN` JWT。自动化运维脚本、CI/CD 与监控抓取急需可独立吊销、零明文落库、严格最小权限隔离的机器凭据体系。

## 决策

### 1. API Key 凭据格式、零明文存储与常量时间校验

- 格式：`tkv_<8位Base62前缀>_<43位Base64URL(256-bit CSPRNG随机密钥)>`（固定 `tkv_` 前缀便于代码扫描与日志脱敏识别）。
- **创建瞬间仅回显一次明文**：`POST /api/v1/api-keys` 返回 `ApiKeyCreateResponse(ApiKeyView, plaintextKey)`；列表接口永不返回 `keyHash` 或明文。
- **零明文落库**：MySQL 表 `sys_api_key`（Flyway `V17__oidc_and_api_keys.sql`）仅存 `key_prefix`（唯一索引，`tkv_xxxxxxxx`）与 `key_hash = SHA-256(fullKey)`（64 位十六进制，256-bit 熵值抗离线暴力破解且不受 `CONSOLE_JWT_SECRET` 轮换影响）。
- **常量时间比对**：先按 `key_prefix` 定位单行记录，再以 `MessageDigest.isEqual(storedDigestBytes, computedDigestBytes)` 常量时间校验防时序侧信道。
- **双认证头支持**：同时支持 `X-API-Key: tkv_...` 与 `Authorization: Bearer tkv_...`（兼容 Prometheus `bearer_token_file`）；免除 Cookie CSRF 校验。

### 2. 默认拒绝（Default-Deny）细粒度 Scope 白名单拦截

- 引入 `ApiKeyScope` 枚举（`metrics:read`、`instance:read`、`instance:probe`、`backup:read`、`backup:write`、`audit:read`、`cluster:admin`）与 `ApiKeyScopeEnforcementFilter`：
  - 仅作用于 `AuthMethod.API_KEY` 请求，对人类用户 JWT/Cookie 零影响；
  - **硬阻断提权路径**：任何 API Key（含 `cluster:admin`）一律 403 禁止访问 `/api/v1/users/**`、`/api/v1/api-keys/**`、`/api/v1/auth/password`、`/api/v1/auth/logout`、`/api/v1/auth/oidc/**`，杜绝泄露 Key 持久化造后门账号或无限续签新 Key；
  - **严格按 `(HTTP Method, Path)` 白名单放行**：未命中当前 Key 所持 Scope 的任何接口（包括未标 `@PreAuthorize` 的读接口）立即返回 HTTP `403`（`code=40301`）并记入 `op_log`（`API_KEY_DENIED`）；
  - `/actuator/prometheus`、`/actuator/metrics/**`、`/actuator/info` 规则同步升级为 `hasRole('ADMIN') || hasAuthority('SCOPE_metrics:read')`，允许 Prometheus 仅持最小权限 `metrics:read` API Key 抓取指标。

### 3. 属主角色上限联动、即时吊销与全量审计

- 创建时校验所有请求 Scope 均不超过创建者当前 `Role`（`VIEWER` 仅可签只读 Scope、`OPS` 可加签 `instance:probe`/`backup:write`、`ADMIN` 可签 `audit:read`/`cluster:admin`），单用户活跃 Key 上限 20 把；
- 每次校验实时检查 Key 状态（未吊销、未过期）及属主用户实时状态（未禁用、角色未被降权至低于任一 Scope 门槛），任一不满足立即 Fail-Closed 返回 `401`；
- `last_used_at`/`last_used_ip` 采用 60 秒内存节流更新，避免高频监控抓取放大数据库写压力；
- 审计日志中 API Key 操作以 `apikey:<prefix>(<owner>)` 落库，清晰区分人机操作。
