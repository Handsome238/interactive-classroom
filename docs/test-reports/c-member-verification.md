# C 模块验证记录

日期：2026-12-30（首版 2026-12-11；12-14 修复 P0 并发漏通知；12-18 补齐 C1/C2 自测与 H 演练步骤；12-30 补充保留窗口外旧游标恢复闭环真实 MySQL 验证）。负责人：C（刘毅，2024611096）。本机环境：Windows、JDK 21.0.13（`pom.xml` 的 enforcer 要求 JDK 17，本机按 `--release 17` 编译并以 `-Denforcer.skip=true` 运行）、Maven Wrapper 3.9.16、Node v24.21.0、临时专用 MySQL Community Server 8.0.46 测试库（Flyway 执行 V001、V101、V102、V201、V401；未修改已发布迁移）。CI 环境为 Ubuntu 24.04、Temurin JDK 17、Node 24.13.0、MySQL 8.4、Redis 7.4、RabbitMQ 4。

## 后端单元测试结果

执行 `.\mvnw.cmd -B -ntp verify "-Denforcer.skip=true"`：**209 项单元测试全部通过，0 失败、0 跳过**（其中 `edu.classroom.realtime` 相关测试 142 项 + `AuthControllerTest` 登录限流回归 1 项，共 **143 项**）。报告位于 `backend/target/surefire-reports`。

| 测试类 | 数量 | 验证内容 |
|---|---:|---|
| EventVisibilityProjectorTest | 38 | 15 类持久化事件教师/学生权限投影、`joinCode`/`solution` 裁剪、`round_eligibility` 选项重排、历史公布前 `isCorrect=null`、私有举手与通话文字隔离 |
| RoomWebSocketHandlerTest | 21 | `server.hello`、`subscribe`/`unsubscribe`/`ack`/`ping`/`pong`、32 批与 1MiB 背压 `sync.required(BUFFER_OVERFLOW)` + `4408`、3301 条事件并发 `ack` 不阻塞（C-01）、末条通知分发窗口内重连追齐至序号 5（12-14 P0）、重复通知/空可见批次/`4408` 重连游标单调（12-14 P1）、二进制帧与超长帧拒收、`4401`/`4403` 撤权、`LEFT` 优雅退订、100ms 统计合并、15 秒心跳超时 |
| RoomEventsControllerTest | 18 | `API-41` 游标解析、非法参数 `400`、`CURSOR_AHEAD` `409`、`CURSOR_EXPIRED` `410`、空可见页推进、身份与角色鉴权 |
| RateLimitServiceTest | 12 | 第十章全部 8 类限流场景（登录失败、加入课堂、答题、举手、连麦文字、遥测、看板、RTC 令牌桶）、Redis Lua 与有界本地降级 |
| EventCatchupServiceTest | 8 | 游标补齐、保留窗口检查、`untilSeq` 截断、空可见页 `scannedThroughSeq` 推进与 Micrometer 计数 |
| OutboxPublisherTest | 8 | 仅投递 6 个元数据字段、publisher confirm 与 mandatory、退避策略（1/2/5/10/30 秒）、租约栅栏、未确认不标记已发布 |
| RoomWakeupDispatcherTest | 7 | 锁外回调防锁序反转、失败不推进上界、迟到监听者接收已有上界、分发窗口内并发注册不漏末条通知（12-14 P0）、并发失败不误推上界、重叠分发独立追踪最大上界 |
| OutboxRepositoryTest | 5 | Outbox 领取、租约接管、状态回写、指标快照及重复运行数据隔离（C-03） |
| RealtimeConfigurationTest | 5 | 无 RabbitMQ 环境启动/重试/快速关闭安全性、开关关闭零调度与零查询、默认调度契约、独立双线程调度池、RabbitMQ 4 兼容 durable 在线拓扑断言 |
| PresenceRabbitListenerTest | 4 | 跨实例 `presence.changed` 上下线转发、远端重验会话与 `RoomAccess.requireTeacher`、畸形消息拒绝不重排、RabbitMQ 不可用时保留本机直投（C-02） |
| RtcSignalingRelayTest | 4 | `rtc.offer`/`answer`/`ice` 校验、`voice_call` 状态与角色鉴权、协商过期丢弃、跨实例转发与 `senderId` 服务端生成 |
| RoomEventRabbitListenerTest | 3 | `classroom.gateway.<instanceId>` 手动 `ack`、唤醒分发与非法载荷 `nack` 不重排 |
| PresenceServiceTest | 3 | 独立 ZSET 多连接追踪、15 秒窗口边界、Redis 不可用本地降级与 `RoomPresence` 协同 |
| GatewaySessionVerifierTest | 2 | 数据库共享 `SessionRepository` 校验与 8 小时绝对到期边界 |
| MissingEventReconcilerTest | 2 | 活跃课堂每 2 秒核对 `classroom_writer.last_seq` 补偿唤醒、忽略非活跃课堂 |
| GatewayHandshakeInterceptorTest | 1 | 握手提取已认证会话与未登录返回 `401` |
| RoomWebSocketEndpointTest | 1 | Spring 容器内真实 `/ws/v1` 握手、`OriginFilter` 校验与端到端收发 |
| AuthControllerTest（C 扩展项） | 1 | 连续 10 次失败登录后第 11 次返回 `429 RATE_LIMITED` + `Retry-After`，登录成功不计失败、登出触发 WS 撤权 |

## 真实 MySQL 8 集成测试结果

在专用 MySQL 8.0.46 实例上**连续两轮**执行 `.\mvnw.cmd -B -ntp -Pintegration failsafe:integration-test failsafe:verify "-Dit.test=RealtimeMySqlIT" "-Denforcer.skip=true"`，两轮均 **7/7 通过，0 失败、0 跳过**（验证重复使用同一测试库时不出现残留数据串扰）：

| 测试方法 | 验证内容 |
|---|---|
| `concurrentClaimsLeaseTakeoverFailureAndMetricsUseRealInnoDb` | 校验 MySQL 8 InnoDB 与 Flyway 三条迁移；双线程模拟 `app-a`/`app-b` 并发无重复领取 12 条 Outbox；过期租约接管与旧持有者栅栏失效；失败回写 `PENDING`/退避/错误码；积压与最老待发年龄指标；结束后自动清理房间数据 |
| `writerSequencesAndReconciliationWakeOnlyActiveRooms` | 真实 `classroom_writer` 序列核对、仅唤醒本实例活跃课堂、大序号（`9007199254740993` > `Number.MAX_SAFE_INTEGER`）精确传递 |
| `eventsHttpProjectsAllFifteenTypesAndKeepsHistoricalCorrectnessPrivate` | 真实 MySQL `JSON` 列上全部 15 类 `EventType` 投影、学生选项重排、历史 `ROUND_REVEALED` 前 `ANSWER_ACCEPTED.answer.isCorrect` 保持 `null` |
| `invisibleHttpPagesAdvanceTheRawScanAndRespectTheFixedHead` | 连续不可见事件页返回空 `events` 且准确推进 `scannedThroughSeq` 并遵循固定 `headSeq` |
| `httpCursorErrorsAndLeftKickedAccessUseTheSharedContracts` | `CURSOR_AHEAD`（409）、`VALIDATION_FAILED`（400）、`LEFT` 保留访问、`KICKED` 返回 403、裁剪早期事件后返回 `CURSOR_EXPIRED`（410） |
| `replayManifestSnapshotAndEventsPaginationAlignAcrossGAndC` | **A+C+G 联合验证**：`API-42`（G）固定 `headSeq` → `API-43`（G）定位未公布快照 → `API-41`（C）逐页补齐含空可见页推进；验证公布前历史窗口不泄露 `isCorrect`、`LEFT`/`KICKED` 在三接口口径一致、以及早期事件裁剪后 `API-43` 与 `API-41` 同步返回 `410 CURSOR_EXPIRED` |
| `snapshotAndEventsCatchupReconcileWithoutGapsOrDuplicates` | **A+C 联合验证（T09）**：读取 `API-22` 快照后并发推进多类事件至结课，使用 `API-41` 翻页补齐（含超上界 `untilSeq` 截断），核对单调递增、零缺失、零重复、学生侧脱敏且最终 `scannedThroughSeq` 与实时快照 `throughSeq` 一致 |

全量 `-Pintegration` 套件（A + B + C + D + G 共 **126 项**真实 MySQL 集成测试，其中 C 负责 `RealtimeMySqlIT` 7 项 + `RealtimeSelfTestIT` 3 项 = **10 项**）由 GitHub Actions `build-and-test` 作业在 MySQL 8.4 容器上执行验收；本次 12-30 补充保留窗口外恢复闭环测试后已在本地 MySQL 8.0.46（含全部 5 条迁移）上连续两轮复跑 `RealtimeSelfTestIT,RealtimeMySqlIT` 全部 **10/10 通过**。

新增的 C1/C2 固定事件序号预期对照表、以及交给 H 用于跨节点切换（I10）与消息中断（I11）演练的操作步骤见 [C 模块自测与演练步骤](c-realtime-selftest-and-drill.md)。

## 计划书用例与评审跟进映射

| 计划书/评审条目 | 覆盖位置 |
|---|---|
| T04 提交后宕机 / 租约接管与补齐 | `RealtimeMySqlIT.concurrentClaimsLeaseTakeoverFailureAndMetricsUseRealInnoDb`、`OutboxPublisherTest`、`MissingEventReconcilerTest` |
| T05 消息重复投递与游标单调 | `RoomEventRabbitListenerTest`、`RoomWebSocketHandlerTest`、`RealtimeMySqlIT.snapshotAndEventsCatchupReconcileWithoutGapsOrDuplicates` |
| T06 通知中断（RabbitMQ 不可用） | `RealtimeConfigurationTest.unavailableRabbitDoesNotPreventStartupPublishingRetryOrPromptShutdown`、`OutboxPublisherTest`、`PresenceRabbitListenerTest.unavailableRabbitPreservesImmediateLocalDelivery` |
| T07 缓存降级（Redis 不可用） | `RateLimitServiceTest`、`PresenceServiceTest` |
| T08 游标、空可见页与保留窗口 | `EventCatchupServiceTest`、`RoomEventsControllerTest`、`RealtimeMySqlIT`（含 `CURSOR_EXPIRED` 410 与空页推进） |
| T09 快照与增量事件对账 | `RealtimeMySqlIT.snapshotAndEventsCatchupReconcileWithoutGapsOrDuplicates` |
| T12 衔接（G 回放 + C 事件分页） | `RealtimeMySqlIT.replayManifestSnapshotAndEventsPaginationAlignAcrossGAndC`、`tools/smoke-realtime.mjs` |
| T13 身份与权限隔离 | `EventVisibilityProjectorTest`、`GatewayHandshakeInterceptorTest`、`RoomWebSocketEndpointTest`、`RoomWebSocketHandlerTest`、`tools/smoke-realtime.mjs` |
| 评审 C-01 / C-02 / C-03 | `RoomWebSocketHandlerTest`（3301 条并发确认）、`PresenceRabbitListenerTest` + `RealtimeConfigurationTest`（RabbitMQ 4 durable 拓扑）+ `tools/smoke-realtime.mjs`、`RealtimeMySqlIT` 连续两轮重复运行隔离 |
| 12-14 阻塞清单 C-P0 / C-P1 | `RoomWakeupDispatcherTest`（3 项新增并发窗口回归）+ `RoomWebSocketHandlerTest`（重连追齐至 5 及重复通知/空页/`4408` 续订游标单调回归）；保持锁外回调，无锁顺序反转 |
| 12-18 联调清单 C1 / C2 | `RealtimeSelfTestIT`（真实 MySQL 8 固定序号 1～40 校验空可见页、重复唤醒不重复计数、`4408` 后重读真实 `API-22` 快照续订；固定序号 1～7 校验真实 B `RoundStatisticsProviderAdapter` 100ms 合并推送与 `API-31` 对账）+ [C 模块自测与演练步骤](c-realtime-selftest-and-drill.md)（含交给 H 的待发查询与消息中断/跨节点恢复步骤） |
| 12-30 后续验收第 4 项（保留窗口恢复与策略定版） | `RealtimeSelfTestIT.retentionWindowExpiredCursorTriggers4408AndRecoversViaSnapshotAndReplay`（裁剪早期事件后滞后扫描与新订阅均触发 `4408 CURSOR_EXPIRED`、重读真实 `API-22` 快照续订追齐新事件、回放 `API-42/43/41` 边界对齐、以及全量裁剪到快照基线验证）+ [历史事件保留与未来物理清理策略（已定版）](c-realtime-selftest-and-drill.md#五保留窗口外旧游标恢复闭环与历史事件保留策略已定版)（验收期关闭自动物理删除，沿用 90 天保留口径并固化未来清理硬约束） |

## 双实例实时冒烟与契约检查

- **契约与前端基线**：`node tools/check-contract.mjs` 通过（47 项 HTTP 接口一致，`API-41` 状态已同步为 `已实现（MySQL验证）`）；`node --check tools/smoke-realtime.mjs` 语法校验通过；前端 `npm run api:check`、`npm run build`、`npm test`（39 项）全部通过，未变更 OpenAPI 与前端生成类型。
- **双实例真实容器冒烟（`tools/smoke-realtime.mjs`）**：已接入 `.github/workflows/ci.yml` 的 `compose-smoke` 作业，在真实 `app-a` + `app-b` + RabbitMQ 4 + Redis 7.4 + MySQL 8.4 环境中验证：
  1. 非法 `Origin` 与无会话 Cookie 的 `/ws/v1` 握手拒绝；
  2. 教师连 `app-a`、学生连 `app-b` 后的 `server.hello`、`ping`/`pong` 与跨实例 `presence.changed(online=true)` 推送（实测 RabbitMQ 4 + Redis）；
  3. 在 `app-b` 修改并开课后，经 Outbox → RabbitMQ 4 → `/ws/v1` 实时推送至 `app-a` 教师与 `app-b` 学生（同步验证学生侧 `joinCode=null` 脱敏与 `ack`）；
  4. 学生在 `app-a` 建立第二连接后关闭其一不误报离线，再在 `app-b` 退订触发跨实例 `presence.changed(online=false)`；
  5. 教师在 `app-a` 踢出学生后，`app-b` 学生 WS 自动关闭为 `4403` 且 `API-41` 返回 `403`；
  6. 结课后执行跨实例 A+C+G 回放链路（`API-42` → `API-43` → `API-41` 翻页补齐）；
  7. 教师在 `app-b` 登出后，`app-a` 教师 WS 自动关闭为 `4401`。
- 本机无 Docker，双实例容器启动与 `tools/smoke-realtime.mjs` 实际执行结果以推送后 GitHub Actions 的 `compose-smoke` 绿灯记录为准。

## 未覆盖与后续联调边界

1. **B 模块联调**：`RoundStatisticsProvider` SPI 的 100ms 合并推送与答题限流已预留入口，待 B 提交题库/轮次/作答与统计模块后联合验证真实 `stats.updated`。
2. **D 模块联调**：`RtcSignalingRelay` 与 `RtcRabbitListener` 已完成单测与拓扑声明，待 D 提交真实举手/连麦状态机后联合验证媒体与文字限流及双节点 WebRTC 信令。
3. **F 模块联调**：待 F 完成学生端真实 WebSocket 客户端后联合验证断线续传、背压 `4408` 触发快照重读及重新登录跳转。
4. **H 模块验收与 `H-01`**：200 人在线压测（P99 < 1s / 300ms）、节点故障恢复演练及部署阶段不可信转发头清理（`H-01`）由 H 在完整系统验收阶段统筹，C 配合排查与调优。
