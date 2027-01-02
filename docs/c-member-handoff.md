# C 成员交接说明

C 负责的模块为 `edu.classroom.realtime`，涵盖 Outbox 可靠发布器、RabbitMQ 跨实例扇出、100 毫秒活跃课堂上界巡检、WebSocket `/ws/v1` 实时网关、15 类持久化事件权限投影、HTTP 补齐接口 `API-41`、背压控制及全局限流降级。接口契约沿用 `docs/spec/openapi.json`，未变更前端生成类型。

## 已完成的功能

| 模块/入口 | 实现内容 |
|---|---|
| `OutboxPublisher` / `OutboxRepository` | 每 50ms 领取待发或租约到期批次（每批最多 100 条、15 秒租约、租约栅栏防旧持有者覆盖），仅投递 6 个元数据字段到 `classroom.events.v1`（`room.<roomId>`），启用 publisher confirm 与 mandatory；失败按 `1, 2, 5, 10, 30` 秒退避重试 |
| `RoomEventRabbitListener` / `MissingEventReconciler` | 消费各实例独立队列 `classroom.gateway.<instanceId>` 并手动 `ack`，触发 `RoomWakeupDispatcher`（锁外回调防锁反转，同时在锁内追踪 `inFlight` 正在分发上界，确保新订阅不错过末条通知）；对本实例有活跃订阅的课堂按应用配置每 100 毫秒核对 `classroom_writer.last_seq` 补偿唤醒 |
| `API-41` (`GET /api/v1/rooms/{roomId}/events`) | 游标补齐、保留窗口检查（`CURSOR_AHEAD` 409、`CURSOR_EXPIRED` 410、`VALIDATION_FAILED` 400）、`LEFT` 保留回放访问权、`KICKED` 返回 403；空可见批次仍推进 `scannedThroughSeq` |
| `EventVisibilityProjector` | 15 类持久化事件出站投影：学生隐藏 `ROUND_CREATED`、`MEMBER_KICKED` 及他人私有事件；裁剪 `joinCode` 与 `solution`；按 `round_eligibility` 重排选项；历史 `ROUND_REVEALED` 前的 `ANSWER_ACCEPTED.answer.isCorrect` 保持 `null` |
| `/ws/v1` 网关 (`RoomWebSocketHandler`) | 基于 `SID` 会话与 `OriginFilter` 握手；发送 `server.hello`；处理 `subscribe`、`unsubscribe`、`ack`、`ping`/`pong`；拒绝二进制帧（`1008`）；15 秒无心跳断开；采用公平连接锁与逐批调度发送（单批最多 100 条且不超过 256KiB），批次间允许入站 `ack` 及时释放窗口；未确认达到 **32 批**或 **1MiB** 时下发 `sync.required(BUFFER_OVERFLOW)` 并关闭为 **`4408`** |
| 跨实例在线通知 (`PresenceNotifier` / `PresenceRabbitListener`) | 通过 durable `FanoutExchange`（`classroom.presence.v1`）与 durable 15 秒 TTL 队列（`classroom.presence.<instanceId>`，适配 RabbitMQ 4）投递 `NON_PERSISTENT`（15 秒过期）消息，将学生上下线 `presence.changed` 转发至教师所在实例，远端收件时重验会话与 `RoomAccess.requireTeacher`；不写 `room_event` 与 `outbox` |
| 会话与成员撤权 | 接入 `AuthController.logout`、`SessionExpiryFilter` 及跨实例共享 `SessionRepository` 校验，失效关闭 **`4401`**；增量扫描遇 `MEMBER_KICKED` 关闭 **`4403`**，遇 `MEMBER_LEFT` 优雅退订并发送 `unsubscribed` |
| 限流与降级 (`RateLimitService`) | 基于 Redis Lua 脚本实现第十章全部场景限流，Redis 不可用时降级为进程内有界限流并记录 WARN 日志；已接入 `AuthController.login`（失败 10 次后第 11 次返回 `429 RATE_LIMITED` 与 `Retry-After` 响应头，登录成功不计失败） |

## 与各成员的接入点

| 对接成员 | C 已提供的入口/机制 | 接续与配合要点 |
|---|---|---|
| A | `PresenceService`、`RoomSessionRevoker`、`GatewaySessionVerifier` | `subscribe` 与 `ping` 心跳同步调用 `RoomPresence.heartbeat(roomId, sessionUser)`（写入 `classroom:presence:<roomId>:<userId>`）；C 自身多连接追踪使用独立 ZSET 键 `classroom:realtime:connections:<roomId>:<userId>`，不与 `RoomPresence` 冲突 |
| B | `RoundStatisticsProvider` SPI、`RateLimitService`、`EventVisibilityProjector` | 实现 `RoundStatisticsProvider.statistics(roomId, teacher, throughSeq)` Bean 即可自动接入 100ms 合并窗口推送 `stats.updated`；写事件时保持与接口文档第 6 章一致的 `payload` 结构；答题限流可直接调用 `RateLimitService.acquire(RateLimitScenario.ANSWER_SUBMIT, ...)` |
| D | `RtcSignalingRelay`、`RtcRabbitListener`、`RateLimitService` | WS 端 `rtc.offer` / `rtc.answer` / `rtc.ice` 与 `classroom.rtc.v1` 跨实例转发已就绪（基于 `voice_call` 表校验 `CONNECTING`/`ACTIVE` 与 `AUDIO` 模式，服务端生成 `senderId` 并路由）；举手与通话文字限流可调用 `RateLimitService.acquire(RateLimitScenario.HAND_ACTION / CALL_MESSAGE, ...)` |
| F | `/ws/v1` 协议、`API-41`、`applyBatch` 区间约定 | 建连后按 `heartbeatMs=5000` 发 `ping`；收到 `events.batch` 应用完成后再发 `ack`；收到 `sync.required` 或 `4408` 时重读 `API-22` 快照后重订；收到 `4401` 跳转登录，收到 `4403` 退出课堂清理状态 |
| G | `API-41`、`EventVisibilityProjector` | 课后回放可通过 `/events?afterSeq=...&untilSeq=...` 分页补齐，历史公布状态投影口径与实时通道一致 |
| H | Micrometer 指标、`RateLimitService`、配置开关 | 已注册 `classroom_outbox_pending`、`classroom_outbox_oldest_age_seconds`、`classroom_ws_connections`（均带 `instance_id` 标签）与 `classroom_event_replay_total`（`reason=http_catchup`）；`TELEMETRY`/`OBSERVABILITY` 限流可复用 `RateLimitService` |

## 本地与集成验证说明

- **本地基线校验（无 Docker、H2 + Mock 中间件）**：
  - `node tools/check-contract.mjs` 通过（47 个 HTTP 接口与交接表一致，`API-41` 已同步为 `已实现（MySQL验证）`）。
  - `backend` 全量单元测试共 **209 项通过**（其中 `edu.classroom.realtime` 相关单测 142 项 + 登录限流回归 1 项，含 3301 条并发确认补齐、分发窗口内并发注册追齐、重复通知/空可见页/`4408` 续订恢复、RabbitMQ 4 兼容 durable 在线拓扑、15 类事件投影、限流降级、RTC 信令等；本地使用 JDK 21 跳过 enforcer 插件，按 Java 17 目标字节码编译）。
  - `frontend` 执行 `npm run api:check`、`npm run build` 与 `npm test` 全部通过（C 未变更 OpenAPI 与前端代码）。
- **真实 MySQL 8 与双实例容器验收**：
  - 真实 MySQL 8 集成测试共 **10 项**（`RealtimeMySqlIT` 7 项 + `RealtimeSelfTestIT` 3 项），覆盖 `OutboxRepository` 双实例并发领取与租约接管、`MissingEventReconciler` 唤醒、`API-41` 全部 15 类事件 JSON 投影与 `CURSOR_EXPIRED`（410）、A+C 快照补齐对账（T09）、A+C+G 回放联调、**C1/C2 固定事件序号自测**（空可见批次推进、重复通知不重复计数、`4408` 重读真实 `API-22` 快照续订、真实 B `RoundStatisticsProviderAdapter` 100ms 合并推送并与 `API-31` 对账），以及 **保留窗口外旧游标恢复闭环**（裁剪早期事件后滞后连接与新订阅触发 `4408 CURSOR_EXPIRED` → 重读 `API-22` 续订追齐新事件、回放 `API-42/43/41` 边界及全量裁剪到快照基线），并在专用 MySQL 8.0 实例上完成连续两轮重复运行隔离验证（10/10 通过）。
  - 新增双实例实时冒烟脚本 `tools/smoke-realtime.mjs` 并接入 `.github/workflows/ci.yml` 的 `compose-smoke` 作业，在真实双容器 + RabbitMQ 4 + Redis 7.4 + MySQL 8.4 下验证握手拦截、跨实例 Outbox→WS 推送、跨实例 `presence.changed`（含多连接保护）、踢人 `4403`、A+C+G 回放链路与登出 `4401`。
  - **历史事件保留策略已定版（2026-12-30）**：课程验收与演示周期关闭自动物理删除、沿用 90 天默认保留口径；保留窗口外 `410`/`4408` 快照续订恢复闭环已在真实 MySQL 8 验通，未来若需启用物理清理的 5 条硬约束见 [C 模块自测与演练步骤（第五节）](test-reports/c-realtime-selftest-and-drill.md#五保留窗口外旧游标恢复闭环与历史事件保留策略已定版)。
  - 完整测试清单见 [C 模块验证记录](test-reports/c-member-verification.md)；固定事件序号表与交给 H 的消息中断/跨节点演练步骤见 [C 模块自测与演练步骤](test-reports/c-realtime-selftest-and-drill.md)。
