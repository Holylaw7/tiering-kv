# ADR-0374：控制面 JWT 用户状态短期缓存（Wave 4 S5）

- 状态：Accepted
- 日期：2026-12-01
- 关联：Wave 4 S5、v6.1.0 A2（`token_version` 即时吊销）

## 背景

`JwtAuthenticationFilter.verifyActivePrincipal()` 在每次携带 Bearer Token 的 HTTP 请求上均直接调用
`userRepository.findById(candidate.id())`，以校验账号启用状态（`status == 1`）、角色及 `token_version`。
在多运维成员同时打开监控大盘（5s 周期拉取）、高频使用在线终端或后续接入 SSE 断线重连场景下，每次请求都会放大关系型数据库读压。

## 缓存与一致语义（先定语义，再改实现）

| 问题 | 结论 |
| --- | --- |
| 是否引入新依赖或外部缓存中间件？ | **否**。采用纯 JDK 有界 `ConcurrentHashMap` + `System.nanoTime()`，守住控制面单 RDBMS 极简部署红线。 |
| 默认 TTL 与容量上限？ | `console.security.jwt-cache.ttl-ms = 5000`（5 秒），`max-size = 4096`；配置 `ttl-ms <= 0` 一键回退直查 DB。 |
| 本副本吊销（登出 / 改密 / 禁用 / 降级 / 删号）生效延迟？ | **零延迟（即时生效）**。在 `AuthService` 与 `UserService` 写事务提交后（`TransactionSynchronization.afterCommit`）主动驱逐对应 `userId`。 |
| 多副本 HA 跨副本吊销窗口？ | 明确接受 **有界最终一致窗口 `<= ttl-ms`（默认 ≤ 5s）**，不引入共享失效总线或 DB 轮询。 |
| 多副本 HA 刚改密重登是否会因另一副本旧缓存被误踢 401？ | **不会**。当合法签名的 JWT 携带 `candidate.tokenVersion() > cached.tokenVersion()` 时，判定为跨副本已更新版本，立即穿透查库并刷新缓存。 |
| 负缓存（禁用 / 已删除用户）？ | 缓存不可变快照（含 absent 状态），防止已吊销/删除令牌高频重试打穿数据库；用户登录成功或管理员修改状态提交后立即驱逐。 |

## 决策

1. 在 `ConsoleProperties.Security` 下新增 `JwtCache` 配置项（`ttlMs = 5000`、`maxSize = 4096`），并通过环境变量 `CONSOLE_JWT_CACHE_TTL_MS`、`CONSOLE_JWT_CACHE_MAX_SIZE` 暴露。
2. 新增 `io.tieringkv.webconsole.security.UserAuthStateCache`：
   - 以不可变快照 `AuthState(id, username, role, status, tokenVersion)` 存储，绝不缓存 JPA 托管实体；
   - 使用单调时钟 `System.nanoTime()` 判过期，不受系统校时回拨影响；
   - 容量达上限时先回收过期项，仍超限时批量清理最早到期条目，保证堆内存严格有界；
   - 提供 `evictAfterCommit(Long userId)`，在事务提交后同步驱逐（无活跃事务时立即驱逐），避免事务回滚误删或提交前脏回填。
3. 在 `JwtAuthenticationFilter` 中接入 `UserAuthStateCache`；在 `AuthService`（`login` / `changePassword` / `logout`）与 `UserService`（`update` / `resetPassword` / `delete`）接入 `evictAfterCommit`。
4. 在 `ConsoleMetricsBinder` 暴露低基数 Prometheus 指标：`tieringkv_console_jwt_cache_requests_total{result="hit|miss|stale_refresh|bypass|evict"}` 与 `tieringkv_console_jwt_cache_size`。

## 后果与回滚

- **收益**：同一活跃用户在 5s 窗口内的所有认证 API 共享一次 DB 读取，显著压降控制面读 QPS，同时保住本副本即时 401 吊销语义与全量 E2E 契约。
- **权衡**：多副本 HA 下跨副本吊销存在至多 `ttl-ms`（默认 5s）的最终一致窗口。
- **一键回滚**：无需发版，将环境变量 `CONSOLE_JWT_CACHE_TTL_MS=0` 即可立即退回全量直查数据库模式。
