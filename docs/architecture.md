# 架构与公共组件约定

## 部署单元与模块边界

一个后端工程、一个前端工程。后端按领域分包，同一 JAR 部署为 `app-a` 和 `app-b`。业务身份、状态、事件与幂等结果在 MySQL；Redis 只提供可重建的临时状态。每个节点维护自己的 WebSocket 连接，RabbitMQ 为每个节点分别投递通知。

`shared` 只容纳全组稳定使用的基础能力。`infrastructure` 维护安全、消息和运行配置。模块内部按需要添加 `api`（控制器与 DTO）、`application`（事务与用例）、`domain`（规则）、`persistence`（查询）子包，不为每个类制造额外抽象层。跨模块调用通过公开应用服务；不要直接修改另一模块的表。

当前已注册四个身份端点与十一项课堂、成员和当前快照端点（API-01～04、API-12～22）。其余接口由各负责人继续注册，状态清单由 OpenAPI 生成。A 的实现与可复用入口见 [交接说明](a-member-handoff.md)。

## A 已提供的公共基础

| 组件 | 使用方式 | 需要业务模块补充的部分 |
|---|---|---|
| `CurrentUser` | 获取服务端会话身份，`teacher()` 限制教师角色 | 校验具体对象归属 |
| `RoomAccess` | 教师归属、有效成员或允许 LEFT 的历史访问 | 写事务锁内再次检查成员资格 |
| `ClassroomWriter` | 在现有事务中锁定课堂协调行，返回锁后的数据库时间 | 截止判断、状态与容量判断 |
| `EventAppender` | 在相同事务中递增序号，写 `room_event` 和 `outbox` | 构造接口文档规定的完整 payload，出站时按权限裁剪 |
| `IdempotencyExecutor` | 在现有事务中锁住用户/方法/路径/键的记录，返回原结果或执行一次回调 | 请求规范化、权限优先、HTTP 状态与重放响应头 |
| `ApiResponse` / `ApiError` | 成功信封与统一错误码 | 模块自己的业务错误判定 |

这些事务组件使用 `Propagation.MANDATORY`，必须由外层应用服务开启事务。不要在同一个类中自调用 `@Transactional` 方法并以为会启动事务。

## 写操作的固定顺序

1. 控制器校验 DTO 与路径 UUID，从会话取得用户；取得 `Idempotency-Key`，不从请求体取得身份。
2. 进入应用服务写事务，显式使用 `Isolation.READ_COMMITTED`，进行权限初查。这样即使初查后等待了课堂锁，锁后的普通查询也会读取最新已提交状态。
3. 调用 `ClassroomWriter.lock(roomId)`。业务状态、成员资格、题目与截止的决定性校验都在锁后完成。
4. 在执行幂等回调前确认当前权限仍有效。已经撤销权限的人不能凭旧幂等键读取原结果。
5. `IdempotencyExecutor.execute(...)` 处理原成功结果与同键冲突。回调内写业务数据，调用 `EventAppender.append(...)`；幂等结果和事件随业务一起提交。
6. 应用服务事务完成后控制器返回。新建首次 201，重放 200 且 `X-Idempotent-Replay: true`；每次响应生成本次 `requestId`、`serverTime`。

课堂创建尚无协调行：A 先在创建事务中执行幂等逻辑，再创建 `classroom`、`classroom_writer(last_seq=0)` 和原始 `room_snapshot(through_seq=0)`，一并提交。初始快照必须保存当时内容，不能在回放时读取已修改的当前课堂代替。

相同键但字段顺序不同应被认作相同输入。`CanonicalJson` 对对象键排序、对数值进行规范化，保留有序数组；B 对答案选项先校验不得重复，再按集合排序。不要把所有数组都排序，例如选项展示顺序是有意义的。

`RoomService`、`MembershipService`、`RoomLifecycleService` 已落实以上顺序。课堂 version 只在修改、开课、结课时递增，成员变化只追加 roomSeq。加入请求先尝试定位原幂等结果的课堂，并在最终重放前再次校验其成员权限，覆盖加入码复用和另一实例刚提交成功结果的竞态。

结课通过 `answer.RoundClosure.closeForRoomEnd` 关闭 OPEN 轮次，通过 `interaction.InteractionCleanup.forRoom` 取消等待举手、结束活动通话、将关联 SELECTED 项设为 DONE，最后写 ROOM_ENDED；这些更新及对应事件共同提交。离开、移出复用 `forMember`，保留已提交答案与冻结名单。B/D 后续状态转换继续沿用课堂写锁，避免与收尾操作并发穿透。

`RoomSnapshotService.read` 使用独立的只读 `REPEATABLE_READ` 事务，以同一数据库视图读取权限、throughSeq、课堂、最近已发布轮次、本人答案、教师统计、举手、活动互动和最近文字。它调用 `question.RoundViews` 和 `interaction.InteractionViews`；这些读取必须留在外层事务内。快照中不混入 Redis 统计或其他事务的查询结果。

幂等键过期后，业务唯一约束仍生效。B 在新作答前检查原答案：同样选项返回原回执，不同选项冲突。成功结果检查先于截止判断，当前访问权限检查仍最先执行。

## 事件与消息交接

`EventAppender` 已写入待发布记录，**Outbox 发布器由 C 实现**。发布器的完成条件：

- 领取条件考虑 `next_attempt_at` 与 `lease_until`，支持两个发布器竞争和过期租约接管。
- 发布交换机 `classroom.events.v1`，路由 `room.<roomId>`；每个节点的 `classroom.gateway.<instanceId>` 队列绑定 `room.*`。
- 通知只含 eventId、roomId、roomSeq、schemaVersion、occurredAt、traceId，不带学生答案或私有 payload。
- 持久消息、publisher confirm、mandatory；未路由、nack 或超时不标记 PUBLISHED。发布成功后更新状态前宕机可造成重复通知，消费端必须允许重投。
- 节点按数据库 `roomSeq` 扫描；客户端按权限投影后的批次处理。两秒上界核对、100 毫秒统计合并、缓存重建由 C/B 协同完成。

当前 `MessagingConfiguration` 声明了事件与 RTC 交换机和独立队列；没有启动伪造的消息消费者。C 添加真实消费器时按接口文档使用 manual ack。

`/ws/v1` 反向代理和安全校验入口已预留，WebSocket Handler 由 C 实现。Handler 要接入数据库会话、来源白名单、4401/4403 撤销、心跳、有限缓冲和补齐协议。D 与 C 对接 RTC 跨实例转发，不能让客户端指定任意接收者。

## 共享会话与权限

使用 Spring Session JDBC 的 `SPRING_SESSION` 两张表。预登录 CSRF 会话 10 分钟；登录轮换会话 ID、CSRF，记录固定 8 小时到期点。`SessionExpiryFilter` 检查绝对到期时间，因此浏览器活动不会续满 8 小时。

学生读取课堂时 joinCode 为 null；只有拥有者可查看名单和修改课堂。LEFT 成员保留列表与历史访问资格，实时读取/订阅校验使用 `RoomAccess.requireMember(..., false)`，本人历史答案/回放使用 `true`；KICKED 在两种模式下均被拒绝。当前快照属于实时恢复入口，要求 JOINED。

`RoomPresence.heartbeat(roomId, user)` 在验证当前课堂资格后记录 15 秒 Redis 心跳；C 在 WebSocket 心跳中调用。成员列表批量读取这个观测，LEFT/KICKED 始终显示离线；Redis 不可用时按离线处理，成员资格仍由 MySQL 决定。

`SessionUser` 只保存 userId、displayName、role，不含密码哈希。账号密码通过 BCrypt 验证，角色由数据库预置。登录失败限流、WebSocket 会话撤销及在线状态由 C 接入后完成系统联调；本基线的 HTTP 会话验证和退出失效已经可用。

管理接口独立在 8081 使用 Basic 凭证，不复用课堂用户或 Cookie。只在受控管理网络访问，Nginx 不转发。部署时保留内部网络边界，不直接公开后端业务和管理端口。

## 前端交接

- `shared/api/generated.ts` 从 OpenAPI 自动生成；API 模型按 `components['schemas']['Room']` 引用。
- `shared/api/client.ts` 统一同源请求、Cookie、CSRF、错误码和非 JSON 网关错误；业务写请求必须由调用者传入幂等键。
- 超时和网络失败不代表未提交。F 保存原请求，在 B 完成答案查询后先核对再重试，不生成新键。
- `shared/realtime/protocol.ts` 处理扫描区间：空事件批次仍推进游标；新批次有缺口时拒绝推进；状态处理失败时不得 ack。
- E/F 继续完成路由、模块页面、重新登录提示和各自的界面状态。当前登录后工作区只展示入口。

## 技术资料

依赖选型遵循 [Spring Boot 3.5 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) 与 [Vite 运行要求](https://vite.dev/guide/)。会话机制参考 [Spring Session JDBC](https://docs.spring.io/spring-session/reference/guides/boot-jdbc.html)，消息确认语义参考 [RabbitMQ confirmations](https://www.rabbitmq.com/docs/confirms)。本项目业务约定以 `docs/spec` 为准。
