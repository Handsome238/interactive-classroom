# A 成员交接说明

A 负责的 HTTP 接口是 API-01～04、API-12～21，以及与 G 共用的 API-22 当前恢复快照。接口路径、请求字段和响应模型沿用 `docs/spec/openapi.json`，前端生成类型无需变更。

## 已完成的功能

| 接口 | 行为 |
|---|---|
| API-01～04 | CSRF、登录、固定 8 小时共享会话、当前身份、退出撤销 |
| API-12～15 | 教师创建/查询/修改课堂；学生查询参加过且未被移出的课堂；稳定游标分页；创建时保存原始序号 0 快照 |
| API-16～17 | CREATED → RUNNING → ENDED；校验 expectedVersion；结束时共同关闭轮次与互动 |
| API-18～21 | 加入、成员分页、离开、移出；并发容量控制；重入保留首次加入时间；移出后拒绝旧成功结果重放 |
| API-22 | 同一数据库视图下的课堂与事件上界；按身份裁剪轮次、答案、统计、举手、通话和最近 50 条可见文字 |

创建首次返回 201，同键重放返回 200 和 `X-Idempotent-Replay: true`。其他业务写请求返回 200，同键重放同样带该响应头。重放保留原业务数据，信封中的 requestId/serverTime 属于本次请求；新逻辑操作使用新键。

## 与各成员的接入点

| 对接成员 | 已提供的入口 | 接续工作 |
|---|---|---|
| B | `ClassroomWriter`、`IdempotencyExecutor`、`EventAppender`；`RoundClosure.closeForRoomEnd`；`RoundViews.latestPublished` | 在课堂锁内完成轮次/答案写入；冻结名单与选项顺序按基线保存；题库、开题、答题与公布接口继续由 B 实现 |
| C | `RoomAccess`、共享 JDBC 会话、持久事件和 Outbox；`RoomPresence.heartbeat` | 登录限流、Outbox 发布、WebSocket、逐次资格校验、退出/到期/离开/移出后的连接或订阅撤销 |
| D | `InteractionCleanup.forMember/forRoom`；`InteractionViews` | 举手、邀请、媒体状态机和 RTC 接口；相关写入使用同一课堂锁 |
| E/F | OpenAPI 中的 Room/Member/Snapshot 与统一响应；A 的 15 项真实端点 | 将工作区接入接口；保存写请求幂等键；安装快照后以 throughSeq 订阅 |
| G | 当前 `RoomSnapshotService.read`；创建事务写入的序号 0 快照 | 周期/关键节点的历史完整快照、定位、事件重放、知识点和诊断 |
| H | MySQL 集成套件、两实例 HTTP 测试、`tools/smoke-classroom.py` | Compose 故障演示、端到端指标和性能验收 |

`RoundClosure` 与 `InteractionCleanup` 是跨模块收尾入口，放在对应业务包中。A 的服务调用这些入口，B/D 后续完善模块时保留其事务和事件语义。

## 写事务与恢复快照

写服务使用 `@Transactional(isolation = Isolation.READ_COMMITTED)`，先初查权限，再锁 `classroom_writer`，锁后重新校验当前权限。幂等结果查找在状态/版本转换之前；幂等回调内同时写业务、事件和 Outbox。已撤销权限的人不能取得旧成功响应。

加入码在未结束课堂之间唯一，历史课堂结束后可复用。因此加入请求不能只根据当前加入码重放：先定位原请求对应的课堂，取得幂等结果后再次检查它实际指向的成员资格。该竞争场景已有双线程 MySQL 测试。

当前快照使用只读 `REPEATABLE_READ`。所有查询使用同一 JDBC 事务，不锁写协调行，也不读取 Redis 统计。教师取得完整统计；学生只有本人答案，公布前 solution/isCorrect 为 null；通话和文字仅向双方返回；学生 joinCode 始终为 null。

最新已发布轮次按 `throughSeq` 以内最后一条 `ROUND_OPENED` 事件确定，使用其中的 `payload.round.roundId` 读取轮次当前状态与固定题目版本。B 发布题目时必须在同一写事务中保存轮次、冻结名单和完整发布事件；不能只写轮次表。发布时间相同也不会改变轮次顺序。

历史快照需要保存内部完整状态，再按访问者和历史公布时刻生成视图。API-22 的响应已经按当前用户裁剪；G 实现历史快照时应保存足够重建所有合法用户视图的内部状态。序号 0 的 `room_snapshot.state_json` 保存创建时的完整初始课堂，不能用当前课堂标题/容量替换历史初值。

## 成员资格与在线状态

- API-18 在通过身份和请求格式校验后，按 `userId` 调用 C 的 `RateLimitService` / `JOIN_ROOM`。每账号每分钟最多 10 次加入请求，无效加入码和幂等重试也计次；超出返回 `429 RATE_LIMITED` 与 `Retry-After`，不进入成员写事务、不改变已有资格。等待后沿用原幂等键重试。Redis 正常时跨实例共用计数，Redis 不可用时沿用 C 的实例内降级规则。
- `JOINED` 可以读取当前课堂和恢复快照。开题资格仍由 B 的冻结名单决定，新成员不会自动补进既有轮次。
- `LEFT` 可重新加入未结束课堂，并保留本人历史答案/HTTP 回放资格；实时接口与订阅要求重新加入。
- `KICKED` 失去课堂访问权，旧加入码和旧幂等结果都不能恢复资格。
- C 的合法 WebSocket 心跳调用 `RoomPresence.heartbeat(roomId, sessionUser)`，Redis 键为 `classroom:presence:<roomId>:<userId>`，值是服务端毫秒时间，TTL 为 15 秒。
- 成员列表的 online 是临时观测，不能用来决定作答资格。LEFT/KICKED 显示离线；Redis 不可用时显示离线，MySQL 中的资格不变。

离开和移出会取消本人 WAITING 举手、结束本人活动通话，并将关联 SELECTED 举手设为 DONE。结课对整个课堂执行该清理，同时将 OPEN 轮次设为 CLOSED。已有答案和冻结名单保留，截止不会提前公布正确答案。

## 本地验证

运行方式见 [运行与验收](testing.md)，结果见 [A 模块验证记录](test-reports/a-member-verification.md)。新增迁移为 V101、V102，后续 A 迁移从 V103 开始。A 的接口测试使用真实 MySQL；其余成员可使用 `ClassroomIntegrationSupport` 和 `ClassroomFixtures` 编写自己的集成测试。
