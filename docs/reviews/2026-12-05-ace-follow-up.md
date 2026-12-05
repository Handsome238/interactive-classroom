# ACE 已提交代码：修复与联调清单

日期：2026-12-05。检查基线：`8b4f709`。范围是已提交的 A、C、E 模块及它们的接口衔接。

A 的“加入课堂未限流”已在本轮接入 C 的 `RateLimitService`：同一账号每分钟最多 10 次加入请求，超额返回 `429 RATE_LIMITED` 和 `Retry-After`；已加入资格保留，等待后仍用原幂等键重试。无效加入码和重试也计入加入请求配额。实现见 [MembershipController](../../backend/src/main/java/edu/classroom/classroom/MembershipController.java)，回归测试见 [MembershipRateLimitIT](../../backend/src/test/java/edu/classroom/integration/MembershipRateLimitIT.java)。

剩余共 7 项：C 两项代码问题和一项测试隔离问题、E 三项代码问题，另有一项留到 H 的部署验收。B、D、F、G、H 尚未开发的功能不作为本轮缺陷。

## 分工与优先级

| 编号 | 负责人 | 问题 | 处理阶段 |
|---|---|---|---|
| E-01 | E；涉及共享登录状态时与 F 对齐 | 切换教师账号后残留上一账号的课堂缓存 | 优先修复 |
| C-01 | C | 补发事件时阻塞客户端确认，正常连接被误断开 | 优先修复 |
| C-02 | C | 在线状态通知只在本实例发送 | 当前修复，无需等待学生端完成 |
| C-03 | C | 重复使用测试库时 Outbox 测试会取到上次数据 | 修复测试隔离，不作为业务故障 |
| E-02 | E；轮次关闭显示与 B 联调 | 课堂信息、快照和序号可能来自不同状态 | 当前修复状态安装；题目显示后续联调 |
| E-03 | E；若调整返回字段则与 A 对齐 | 已加载的一页成员被当成课堂总人数 | 当前修正统计或显示口径 |
| H-01 | H 主责，A/C 配合 | 不可信转发头可以影响按来源的登录限流 | 完整部署验收时处理 |

## E-01：切换账号后仍显示旧课堂

**复现：**教师甲进入首页并加载课堂，退出后在同一标签页登录教师乙。页面仍可能显示甲的课堂名称、加入码等信息。

`roomsStore` 是模块级共享实例，退出没有清空它；首页发现 `loaded=true` 后跳过读取。定向检查已确认切换身份后旧数据仍留在缓存中。

- 位置：[共享课堂缓存](../../frontend/src/features/teacher/state/rooms.ts)、[教师首页](../../frontend/src/features/teacher/TeacherHome.vue)、[退出入口](../../frontend/src/shared/components/WorkspaceShell.vue)。
- 建议：缓存与 `userId` 绑定；退出、身份变化时清理并重新加载。同时防止旧账号尚未完成的请求回写新账号页面。
- 验收：同标签页切换两个教师账号，乙只能看到自己的课堂；甲的延迟请求不能覆盖乙的数据。

## C-01：补发期间无法处理确认消息

**复现：**待扫描区间有 3301 条事件，每批最多 100 条。客户端收到首批后立即发送 `ack`，确认处理仍被服务器连接锁挡住；发送 32 批后触发 `BUFFER_OVERFLOW`，以 `4408` 关闭。

`enqueueBatches` 在持有 `synchronized(connection)` 时执行整个 `sendBatches` 循环，而入站确认也需要同一把锁。该现象已通过生产 Handler 和独立确认线程复现。

- 位置：[RoomWebSocketHandler](../../backend/src/main/java/edu/classroom/realtime/api/RoomWebSocketHandler.java) 的 `enqueueBatches`、`sendBatches`、`acknowledge`。
- 建议：分批安排发送，让确认处理可以在批次之间运行，同时保证游标和缓冲计数的一致性。不要通过单纯提高缓冲上限掩盖阻塞。
- 验收：及时确认的客户端能补齐超过 32 批的事件；真正不确认的客户端仍按 32 批或 1 MiB 上限触发恢复流程。

## C-02：在线通知缺少跨实例转发

**复现：**教师连接 `app-a`，学生连接 `app-b`。学生上线后，`app-a` 的教师连接收不到 `presence.changed`；同在 `app-b` 的教师对照连接可以收到。

`presenceChanged` 只调用本实例的 `RealtimeConnectionRegistry.deliver`。Redis 中保存了在线观测，并不会自动把这条通知送到另一实例。

- 位置：[在线通知发送](../../backend/src/main/java/edu/classroom/realtime/api/RoomWebSocketHandler.java)、[本机连接注册表](../../backend/src/main/java/edu/classroom/realtime/application/RealtimeConnectionRegistry.java)。
- 建议：将临时在线变化转发到教师所在实例，并保留教师权限校验；在线观测不写入持久课堂事件日志。
- 验收：教师、学生连接不同实例时，上线和离线通知都能到达；同一学生有多个连接时，关闭其中一个不应误报全部离线。

## C-03：Outbox 集成测试受上次运行数据影响

**复现：**保留专用 MySQL 测试库，再次运行 `./mvnw -Pintegration verify`。`RealtimeMySqlIT.concurrentClaimsLeaseTakeoverFailureAndMetricsUseRealInnoDb` 在核对领取到的事件 ID 时失败，其中混入了上次运行遗留的 Outbox 事件。备份旧测试库、重建空测试库后，全量 177 项后端测试通过。

测试将自己生成的记录的 `next_attempt_at` 改成固定的 `2000-01-01`，试图让它们排在队首；重复运行时，旧记录也可能带着这个时间。领取操作面向整个 Outbox，不能保证只取到当前测试生成的 12 条记录。

- 位置：[RealtimeMySqlIT](../../backend/src/test/java/edu/classroom/integration/RealtimeMySqlIT.java) 的 `concurrentClaimsLeaseTakeoverFailureAndMetricsUseRealInnoDb`。
- 建议：为这组领取测试提供独立测试数据范围或独立测试库，并在测试生命周期内完成清理；保留真实的全局领取逻辑，避免只修改排序时间掩盖数据干扰。
- 验收：针对同一专用测试环境连续运行两次集成测试，均能通过；不会领取其他测试遗留的事件，也不会误删开发数据。
- 影响：目前确认的是测试重复运行的稳定性问题，不能据此认定生产环境的 Outbox 领取有错。

## E-02：课堂状态和恢复快照不一致

已确认两个表现：

1. `getRoom` 与 `readSnapshot` 并发读取，跨越一次开课提交时，页面可以显示旧的 `CREATED`，同时持有新快照的 `RUNNING` 和新序号。
2. `install` 只替换 `snapshot.room`。当快照中有 OPEN 题目时，结课成功后课堂变为 ENDED，题目仍可能显示 OPEN，快照序号也保留旧值。

- 位置：[控制台状态](../../frontend/src/features/teacher/state/room-console.ts) 的 `load`、`install`、`perform`，以及 [当前轮次展示](../../frontend/src/features/teacher/RoomConsolePage.vue)。
- 建议：安装快照时以它包含的 `room` 和 `throughSeq` 为同一份状态；写操作后重新取得完整快照，或通过已提交事件一致地推进状态。不能只改一部分内容并沿用旧序号。
- 当前验收：在两次读取之间提交开课，控制台状态、版本和快照应一致。
- 后续联调：B 接入题目发布后，验证结课会同步显示轮次关闭。B 的发布接口尚未完成本身不算本轮问题。

## E-03：分页人数被显示为总人数

**复现：**课堂有 25 名已加入学生，首屏只加载 20 名，页面“已加入 / 在线”按这 20 名计算；点击“加载更多”后数字才变成 25。实际成员没有变化，显示的“总人数”却随分页变化。

- 位置：[人数计算](../../frontend/src/features/teacher/state/room-console.ts) 的 `joinedCount`、`onlineCount`，以及 [人数展示](../../frontend/src/features/teacher/RoomConsolePage.vue)。
- 建议：如果统计已加载成员，文案应明确说明；如果展示课堂总数，需要取得覆盖全部成员的统计。新增接口字段时先与 A 对齐，不能直接把分页数组长度当成总数。
- 验收：至少 25 名成员，包含 JOINED、LEFT、KICKED 和不同在线状态；翻页不能改变同一时刻的课堂总数。

## H-01：部署阶段清理不可信转发头

当前 Nginx 使用 `$proxy_add_x_forwarded_for`，会保留客户端自带的地址；后端启用 `forward-headers-strategy: framework`，登录限流使用处理后的 `getRemoteAddr()`。在实际 Spring 转发头处理与限流组件的本地检查中，修改请求头可以绕过按来源的 10 次限制。账号级失败限制仍生效。

- 位置：[Nginx 配置](../../infra/nginx/default.conf)、[后端转发头配置](../../backend/src/main/resources/application.yml)、[登录入口](../../backend/src/main/java/edu/classroom/identity/AuthController.java)。
- 建议：由可信代理入口生成来源信息，清理客户端提供的 `Forwarded` 和不可信 `X-Forwarded-*`。如果还有上游代理，先明确可信代理链，再提取真实来源。
- 验收：同一真实来源改变伪造头、轮换账号发起失败登录，第 11 次仍受来源限流约束；不同真实来源按规则分别计数。
- 阶段：留到 H 接手完整部署时统一处理，不要求其他成员为此暂停功能开发。

## 本轮验证与后续安排

原基线 `8b4f709` 的 174 项后端测试、39 项前端测试、构建与接口检查通过。上述问题来自额外的状态、并发和组件复现，说明现有测试尚未覆盖这些情况。

A 本轮新增 3 项集成测试，覆盖加入配额、等待秒数、时间窗口到期后的原键重放、不同账号隔离、无效加入码计数，以及 24 个并发 HTTP 请求的配额控制。干净测试库中，138 项单元测试和 39 项 MySQL 集成测试全部通过，共 177 项。复用旧测试库时出现的失败单列为 C-03。

本地使用真实 MySQL，限流使用 C 现有的实例内降级实现。另已在 [双实例验收脚本](../../tools/smoke-classroom.py) 中加入跨节点配额检查：同一学生交替访问两个节点，前 10 次按业务规则处理，第 11 次应返回 `429 RATE_LIMITED` 和有效的 `Retry-After`。该脚本由现有 GitHub Actions 的 `compose-smoke` 在真实 Redis 和双后端环境中执行，最终结果见对应提交的 Actions 检查。

建议 E 先处理 E-01，C 先处理 C-01，再完成各自其余当前问题。修复时补上对应回归测试；B/D/F/G/H 尚未完成的模块按原分工继续开发，不计入本清单的问题数量。
