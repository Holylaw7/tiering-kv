# ADR-0391: Helm Chart 企业级 OIDC Fail-Closed 门禁与真实 CNCF Dex 端到端 CI 验证

- **状态**：已采纳（Wave 8C / `v6.9.0`）
- **关联**：[ADR-0389](ADR-0389-console-api-key-rbac-and-audit.md)、[ADR-0390](ADR-0390-console-oidc-pkce-sso-and-cookie-csrf.md)

## 1. 背景与问题

Wave 8A 与 Wave 8B 已在 `console-server` / `console-web` 完成细粒度 API Key、OIDC/OAuth2 PKCE (S256) 登录与 `HttpOnly` Cookie + 双重提交 CSRF 防护。为避免企业级鉴权停留在单机或 mock 层面，必须补齐云原生交付与真实 IdP 证伪最后一公里：

1. **Helm Chart 一等公民支持与 Fail-Closed 门禁**：避免用户误将 `clientSecret` 明文写死进 Deployment 环境变量，或在开启 OIDC 时漏配 `issuerUri` / `clientId` / `redirectUri` / 角色组映射，甚至误配 `unmappedRolePolicy=ADMIN` 导致未授权提权或同时关闭 OIDC 与本地登录锁死控制台。
2. **真实 OIDC Provider 端到端验证**：引入 CNCF 生产级轻量 OIDC 提供商 `ghcr.io/dexidp/dex:v2.45.1`（原生支持 `staticPasswords.groups`、`preferred_username`、PKCE S256 与 RSA JWKS），在 CI 并行新增 `docker-compose-oidc-e2e` 独立作业，端到端真实走完 `Nginx (console-web) -> console-server -> Dex -> MySQL -> tiering-kv` 全栈链路。

## 2. 核心设计

### 2.1 Helm `consoleServer.oidc` 模板与 Fail-Closed 守卫

- `values.yaml` 新增 `consoleServer.oidc.*` 配置段（默认 `enabled: false`，100% 向后兼容存量部署）；
- `templates/_helpers.tpl` 新增 `tiering-kv.consoleOidcSecretName` 与 `tiering-kv.validateConsoleOidc`：
  1. 当 `oidc.enabled=false && oidc.localLoginEnabled=false` 时模板直接 `fail` 阻断，防止控制台完全锁死；
  2. 当 `oidc.enabled=true` 时，强制校验 `issuerUri`、`clientId`、`redirectUri` 非空，且 `existingSecret` 与 `clientSecret` 不可同时为空；
  3. 强制校验 `unmappedRolePolicy` 仅允许 `DENY` 或 `VIEWER`（绝不允许 `ADMIN` / `OPS`）；
  4. 当 `unmappedRolePolicy == DENY` 时，强制要求 `adminGroups` / `opsGroups` / `viewerGroups` 至少配置一组。
- `templates/console-oidc-secret.yaml`：仅在 `consoleServer.enabled && consoleServer.oidc.enabled && empty consoleServer.oidc.existingSecret` 时独立渲染 `<fullname>-console-oidc-secret`，与 `consoleServer.security.existingSecret` 正交解耦；
- `templates/console-server-deployment.yaml`：`CONSOLE_OIDC_CLIENT_SECRET` 严格通过 `valueFrom.secretKeyRef` 注入，绝不出现明文 `value`。

### 2.2 真实 CNCF Dex + API Key 全栈 E2E 作业（`docker-compose-oidc-e2e`）

- 复用 `deploy/console/docker-compose.yml` 并叠加 `deploy/console/docker-compose.oidc-e2e.yml` 启动 `mysql` + `tiering-kv` + `dex (ghcr.io/dexidp/dex:v2.45.1)` + `console-server` + `console-web`；
- 利用 `OidcClient` 的端点分离能力：`issuerUri=http://127.0.0.1:5556/dex`、`authorizationEndpoint=http://127.0.0.1:5556/dex/auth`（供宿主机客户端跳转）、`tokenEndpoint=http://dex:5556/dex/token` 与 `jwksUri=http://dex:5556/dex/keys`（供容器内 `console-server` 直连 Dex 换票与拉取真 RSA JWKS）；
- `scripts/console-oidc-apikey-e2e.sh` 端到端证伪：
  1. `outsider@corp.local`（无角色组）走完真实 Dex PKCE 认证后被 `unmappedRolePolicy=DENY` 拦回 `/#/login?oidc_error=unmapped_role`，并落库 `OIDC_LOGIN_DENIED` 审计；
  2. `viewer@corp.local`（`tiering-viewers`）登录后下发 `HttpOnly` `tk_console_session` + `XSRF-TOKEN`，URL 零令牌，`/auth/me` 返回 `VIEWER` + `OIDC`，访问 `/api/v1/users` 被 403 拦截；
  3. `admin@corp.local`（`tiering-admins`）登录后 `/auth/me` 返回 `ADMIN` + `OIDC`；Cookie 模式写请求缺失 `X-XSRF-TOKEN` 返回 `403 (code=40302)`，携带匹配 `X-XSRF-TOKEN` 放行；
  4. 使用 Cookie + XSRF 签发 `metrics:read` API Key：放行 `/api/v1/dashboard/overview` 与 `/actuator/prometheus`，硬拒绝 `/api/v1/keys/scan`、`/api/v1/instances/1/probe`、`/api/v1/users`、`/api/v1/api-keys`（40301）；
  5. 签发 `instance:probe` API Key（无需 XSRF 头）：放行 `POST /api/v1/instances/1/probe`（200），拒绝 `/api/v1/backups`（40301）；
  6. 吊销 `metrics:read` API Key 后立刻 401；
  7. 校验 Cookie 登出（带 `X-XSRF-TOKEN`）吊销旧 Cookie（随后 401）、本地管理员账号向后兼容正常登录，并校验 `op_log` 完整留痕 `OIDC_LOGIN`、`OIDC_LOGIN_DENIED`、`API_KEY_CREATE`、`API_KEY_DENIED`、`API_KEY_REVOKE`。
