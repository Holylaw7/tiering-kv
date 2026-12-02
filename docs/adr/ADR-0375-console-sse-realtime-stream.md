# ADR-0375：监控与告警 SSE 实时推送架构（Wave 4 U1-b）

- 状态：Accepted
- 日期：2026-12-01
- 关联：Wave 4 U1-b、Wave 2A H3（监控采集租约选主）

## 背景

控制台仪表盘此前依赖前端 `usePolling`（5s 递归 `setTimeout`）轮询 `overview` 与 `trends`，存在空转请求与告警触达延迟问题。
引入 Server-Sent Events（SSE）实现实时推送时，必须同时满足三项生产约束：
1. **安全与 CSP**：严禁通过 URL Query 传递长效 JWT（`?token=` 会泄露至 Nginx 与代理日志）；
2. **双副本 HA 无新中间件**：`MonitorService` 仅在持有租约的主副本采集落库，但浏览器的 SSE 长连接可能落在备副本，且严禁为此引入外部 Redis/MQ；
3. **防配额泄漏**：代理/客户端异常断连时必须及时清理 `SseEmitter` 并回收单用户与全局连接配额，杜绝误限流 `429`。

## 语义与约束表

| 问题 | 结论 |
| --- | --- |
| 传输鉴权方式 | 前端基于 `fetch()` + `ReadableStream` 携带标准 `Authorization: Bearer <jwt>` 请求头，满足 `connect-src 'self'` CSP，零 `?token=` 参数。 |
| 代理层配置 | `console-web/nginx.conf` 与 `deploy/console/nginx-ha.conf` 独立配置 `location /api/v1/stream/`：`proxy_buffering off`、`gzip off`、`proxy_read_timeout 3600s`、`Connection ""`；服务端同步返回 `X-Accel-Buffering: no`。 |
| HA 主/备双路径推送 | 主副本 `MonitorService` 落库后即刻通过 `DashboardSseHub` 本地推送（< 50ms）；备副本在**存在活跃订阅时**每 `2.5s` 执行轻量 DB 游标尾随（`findLatestByInstanceIds` + 活跃告警计数 + 实例状态），零外部中间件，无订阅时零 DB 查询。 |
| 配额限制与回收红线 | 默认单用户上限 `5`、全局上限 `200`，超限在创建 `SseEmitter` 前直接返回 `429`；每个订阅持有 `AtomicBoolean released` 幂等锁，经由 `onCompletion`、`onTimeout`、`onError`、事件发送失败以及 **`20s` 心跳写入失败** 任意路径立即清理并释放配额。 |
| 前端降级策略 | 标签页切后台主动断开释放配额；连接失败按 `1s→2s→4s→15s` 退避，连续失败 3 次自动无缝降级回既有 `usePolling`；收到 `401` 立即中止不再重试。 |

## 决策

1. 在 `ConsoleProperties` 新增 `console.stream.*` 配置（`enabled`、`max-connections-per-user=5`、`max-global-connections=200`、`heartbeat-interval-ms=20000`、`standby-poll-interval-ms=2500`、`emitter-timeout-ms=1800000`）。
2. 新增 `DashboardSseHub` 与 `StreamController`（`GET /api/v1/stream/dashboard`），推送 `connected`、`metrics`、`alert_summary`、`instance_status` 四类标准 SSE 事件与 `: ping` 注释心跳。
3. 在 `SecurityConfig` 放行 `DispatcherType.ASYNC`，避免无状态 JWT 配置下 SSE 结束/超时异步派发产生误 401 日志。
4. 在 `ConsoleMetricsBinder` 暴露 `tieringkv_console_sse_connections_active`（Gauge）与 `tieringkv_console_sse_events_total{type}`（Counter）。
5. 前端新增 `console-web/src/composables/useEventStream.ts` 接入 `DashboardView.vue` 与 `DefaultLayout.vue` 告警徽标。

## 后果与回滚

- **收益**：仪表盘趋势点与告警状态实时触达，双副本 HA 与单 RDBMS 极简部署完全兼容；断连与限流边界可证伪验证。
- **一键回滚**：设置 `CONSOLE_STREAM_ENABLED=false` 时流端点返回受控降级，前端自动回落至既有 5s `usePolling`，无业务中断。
