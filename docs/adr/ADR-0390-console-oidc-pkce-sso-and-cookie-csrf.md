# ADR-0390: 零新增依赖 OIDC PKCE (S256) 单点登录、`HttpOnly` 会话 Cookie 与严格边界 CSRF 防护

- 状态：Accepted（Wave 8B / `v6.9.0`）
- 关联：`ADR-0389`（细粒度 API Key 与默认拒绝 Scope 拦截）、`ADR-0368`（生产配置门禁）

## 背景

企业级部署需要将 Tiering-KV 控制台接入现有 OIDC/OAuth2 身份提供商（Dex、Keycloak、Okta、Azure AD 等），同时必须满足 4 项严格安全边界：
1. 走标准 Authorization Code + PKCE (S256)，严格校验 `state`、`nonce` 与非对称 JWKS 签名，绝不向前端暴露 IdP `id_token` / `access_token` / `client_secret`；
2. 兼容无状态多副本 HA 架构（`replicaCount >= 2`）；
3. SSO 浏览器会话使用 `HttpOnly; SameSite=Lax` Cookie + 双重提交 `XSRF-TOKEN`，且 CSRF 校验严格限定于走 Cookie 认证的写请求，免除 `Authorization: Bearer` 与 `X-API-Key`；
4. 保持零新增 Maven 第三方依赖（守住 Trivy 0 CVE 红线）与 OIDC 关闭时 100% 向后兼容。

## 决策

### 1. 零新增依赖 OIDC 引擎（JDK 21 `HttpClient` + 既有 `jjwt 0.13.0` + Jackson 3）

- 新增 `OidcClient` 直接复用 `console-server` 既有的 `jjwt 0.13.0`（`Jwks.setParser()` + `Jwts.parser().keyLocator(...)`）与 JDK 21 `HttpClient`：
  - 缓存 Discovery 文档（`/.well-known/openid-configuration`）与 JWKS 公钥集，`kid` 未命中时触发带 10 秒冷却的单飞刷新（支持密钥轮换并防 DoS）；
  - 仅放行非对称签名算法白名单（`RS256/384/512`、`ES256/384/512`、`PS256/384/512`），硬拒绝 `alg=none` 与 `HS*` 算法混淆；
  - 严格校验 `iss == issuerUri`、`aud` 包含 `clientId`（多 `aud` 强校 `azp == clientId`）、`exp`/`nbf`（可配时钟偏移）及 `nonce` 常量时间一致。

### 2. 多副本 HA 原子状态消费与 Login CSRF 防护

- 复用 `V17__oidc_and_api_keys.sql` 中的 `sys_oidc_auth_state` 表存储 `state_hash`、`tx_hash`、`nonce`、`code_verifier`、`redirect_path`、`consumed` 与 `expires_at`；
- `/api/v1/auth/oidc/authorize` 签发 `HttpOnly; SameSite=Lax; Path=/api/v1/auth/oidc` 的浏览器绑定 Cookie `tk_oidc_tx`；
- `/api/v1/auth/oidc/callback` 以常量时间核验 `tk_oidc_tx` 并通过 `UPDATE sys_oidc_auth_state SET consumed = 1 WHERE id = ? AND consumed = 0 AND expires_at > ?` 实现跨副本严格单次消费，彻底杜绝 Login CSRF 与回调重放。

### 3. Claim → RBAC 最小权限映射与账号防劫持

- 支持顶层与点分嵌套 Claim（如 `groups`、`realm_access.roles`）映射到 `admin-groups` / `ops-groups` / `viewer-groups`（取最高角色，每次登录实时同步，降权立即递增 `token_version` 吊销旧会话）；
- `unmapped-role-policy` 默认 **`DENY`**（Fail-Closed 返回 403 + 审计 `OIDC_LOGIN_DENIED`），仅允许显式放宽至 **`VIEWER`**，严禁设为 `ADMIN`/`OPS`；
- 联邦用户严格按 `(external_issuer, external_subject)` 唯一索引关联，绝不因 `preferred_username` 与本地 `admin` 撞名而劫持本地管理员；OIDC 账号严禁本地口令登录或修改本地密码。

### 4. `HttpOnly; SameSite=Lax` 会话 Cookie 与严格边界 CSRF 防护

- OIDC 回调成功后签发 `tk_console_session`（`HttpOnly; SameSite=Lax; Path=/`，HTTPS 下自动 `Secure`）与非 HttpOnly `XSRF-TOKEN`；URL 零令牌、前端 `localStorage` 零令牌；
- `JwtAuthenticationFilter` 按优先级 `X-API-Key` → `Authorization: Bearer` → `tk_console_session` Cookie 认证，并在 `UserPrincipal.authMethod` 精确标记认证来源（`API_KEY` / `JWT` / `COOKIE`）；
- 新增 `CookieCsrfFilter`：仅当 `principal.isCookieAuth()` 且请求方法不属于 `GET/HEAD/OPTIONS/TRACE` 时，强制以 `MessageDigest.isEqual` 校验 `XSRF-TOKEN` Cookie 与 `X-XSRF-TOKEN` 请求头一致；对 `Authorization: Bearer` 与 `X-API-Key` 请求完全免除 CSRF 校验。
- 新增无条件启动校验器 `OidcConfigValidator`（全 profile 生效）并在 `ProductionConfigGuard` 中硬拦截 `prod` 下 `console.oidc.allow-insecure-http=true`。
