# 在线互动课堂 · 个人修复、功能联调与系统验收分工

2026-12-18 · 检查版本 [`0c70ed7`][commit] · [项目计划书][plan] · [接口文档][spec]

**A 负责整体功能联调和代码检查，H 负责组织系统验收。** 各成员先修复并自测自己的模块，按功能分批推送到 `main`。大家可以分开做，不用等八个人同时在线。

这次先处理两项 **P0**。F 修复切题后旧答案自动提交的问题，B 修复同一份答案重复请求被限流的问题。两项可以并行。其他人按下表继续，C、E、G 本轮没有新复现的阻塞缺陷，先补自测和联调所需的工具、样例。

| 成员 | 先做什么 | 交付内容 |
| --- | --- | --- |
| [F 学生端](#f-学生端) | **P0** 阻止跨轮误提交，再隔离账号草稿、补历史回放入口 | 切题、切账号、重新进入回放的自测结果 |
| [B 题库与作答](#b-题库与作答) | **P0** 修复重放限流，再处理多选换序和统计轮次错位 | 回执、错误码和逆序发布的测试结果 |
| [D 举手与连麦](#d-举手与连麦) | **P1** 修复直接点名后仍在排队的问题 | 邀请、拒绝、超时和转文字的状态记录 |
| [H 部署与系统验收](#h-部署与系统验收) | **P1** 修复限流和对账脚本，组织故障演练、正式压测与数据核对 | 环境说明、原始数据、对账结果、系统验收报告 |
| [C 实时通信](#c-实时通信) | **P1** 自测游标、补发、重复通知和统计推送 | 可重复执行的测试用例及预期事件序号 |
| [E 教师端](#e-教师端) | **P1** 补教师页测试和绘制计时 | 页面验证脚本、统计和举手绘制记录 |
| [G 回放与诊断](#g-回放与诊断) | **P1** 自测回放与诊断边界 | 师生回放对照表、二测样例和预期值 |
| [A 功能联调与代码检查](#a-整体功能联调与代码检查) | 检查提交，先复测 F1、B1，再跑完整课堂流程 | 代码问题、功能联调结果和复现步骤 |

## 修好后怎么交接

1. **先自测。** 按自己的编号检查修复结果。可以用本模块的测试数据或模拟接口，说明测到了哪一步。依赖别人的功能还没就绪时，把卡住的步骤告诉 A，其他任务照常做。
2. **直接推送到 `main`。** 按功能分小次提交。提交后先执行 `git pull --rebase origin main`，确认本地检查通过，再执行 `git push origin main`。不要强推。
3. **在群里通知 A。** 一条消息写清任务编号、提交号、自测结果和待验证项。下面是格式示例。

> F1 ｜ 已推送 main ｜ （填入提交号） ｜ 模拟 503 后切题，第二轮自动提交 0 次 ｜ 请 A 用真实后端复测

A 拉取最新代码，检查改动并复测功能，把通过联调的提交号和功能记录发给 H。H 按该版本组织系统验收、汇总实测数据并出具报告。功能问题由 A 跟进复测，故障恢复、性能和对账问题由 H 跟进复测，代码由对应模块负责人修复。

**优先级**　P0 先修，P1 在整体验收前完成，P2 随交付整理。“已复现”有实际操作结果，“代码核对”来自当前实现，“自测准备”用于补齐验证条件。

## F 学生端

### F1 · P0 · 已复现 · 上一题自动答到了下一题

第一轮选 `opt_a`，点击一次提交，让请求返回 `503`。在自动重试前截止第一轮、发布同样含 `opt_a` 的第二轮。浏览器把原选项和同一个请求键发往第二轮，后端返回 `201`，查询第二轮本人答案也能读到 `opt_a`。学生失去了自己作答的机会。

- [ ] 提交时固定用户、课堂、轮次、选项和请求键。查询本人答案与重试都用这组值。切题、离开页面或退出登录时停止旧任务，迟到的结果不能覆盖新题或清掉新草稿。
- [ ] **自测**　重现上述操作，第二轮自动提交次数为 0，本人答案为空，学生仍能手动作答。另测第一轮已保存但响应丢失，重连后能按原轮次找回回执。

### F2 · P1 · 已复现 · 切换账号后带出上一人的选择

- [ ] 学生甲选题后不提交，在同一标签页退出，学生乙进入同一课堂、同一轮，仍能看到甲的勾选。草稿键加入用户 ID，退出时清理对应状态。自测时乙应看到空选项，甲在自己登录期间刷新仍可恢复草稿。

### F3 · P1 · 代码核对 · 离开课堂后缺少回放入口

- [ ] [学生首页][studentHome]目前只有加入表单。用 API-13 `GET /rooms` 列出可访问的历史课堂，支持分页并直达回放。主动离开者可看历史，被移出者看不到入口，直接访问也被拒绝。

排查时可从[草稿键][draft]、[提交与核对][submit]和[等待重试][retry]三处入手。

## B 题库与作答

### B1 · P0 · 已复现 · 成功请求重放也被限流

同一学生、同一轮、同一请求键和内容，向两个后端实例并发提交 100 次。实际收到 **1 次 `201`、9 次 `200`、90 次 `429`**，成功请求对应同一份答案。测试时两个实例分别在本地限流，具体被拒次数随环境变化。[作答控制器][limit]在识别重放前就扣减配额。

- [ ] 保留权限校验。已成功的同键重放直接返回原结果，已存在的相同逻辑答案返回原回执。每学生每秒 5 次的限制用于新逻辑提交。补一条单实例重复请求测试，确认同键重放不消耗新提交配额。
- [ ] **自测**　首次提交返回 `201`，随后在一秒内用原键重放至少 6 次，每次都返回 `200` 和同一个 `answerId`。截止后重试仍得到原回执，新逻辑请求超额时仍限流。A 用双实例重放 100 次，检查同一请求是否只生效一次。

### B2 · P1 · 已复现 · 多选题只换顺序也报冲突

- [ ] 同一键先交 `["a","b"]`，再交 `["b","a"]`，第二次返回 `409 IDEMPOTENCY_CONFLICT`。在[计算请求哈希之前][normalize]校验重复值并排序。自测时换序返回 `200` 和原回执，真正改答时，同键返回 `IDEMPOTENCY_CONFLICT`，换键返回 `ANSWER_ALREADY_SUBMITTED`。

### B3 · P1 · 已复现 · 逆序发布时统计对应了旧题

- [ ] 先建甲题、再建乙题。先发布乙题并截止，再发布甲题并提交 1 份答案。甲题快照显示 1 人，[推送统计查询][latest]却取了乙题的 0 人。按最后一条 `ROUND_OPENED` 的课堂序号选轮次，与 [A 的快照逻辑][snapshotRound]一致。
- [ ] **自测**　用上述顺序建题、发布并作答，检查 API-31 和推送统计查询都取到甲题的 1 份答案，统计的 `throughSeq` 覆盖这份答案的 `roomSeq`。

## D 举手与连麦

- [ ] **D1 · P1 · 已复现**　学生先举手，教师从名单直接点名。通话已是 `INVITED`，该生还在 `WAITING` 队列，拒绝后也没消失。[邀请逻辑][invite]在 `handId` 为空时跳过了队列处理。持有课堂写锁时按学生查找等待项，关联到通话并改为 `SELECTED`。无举手记录的学生仍能直接点名。
- [ ] **自测**　分别从队列和名单邀请，确认同一学生的旧等待项消失。拒绝、撤回、超时后可以重新举手，课堂最多有一个活动通话。
- [ ] **D2 · P1 · 自测准备**　检查邀请 30 秒未响应会释放名额，接受后 20 秒仍未连通会沿用原 `callId` 转文字。补上拒绝麦克风和非通话方发送信令的测试，记录预期状态。

## H 部署与系统验收

**H 负责准备环境、组织和执行系统测试、分析结果并编写验收报告。** 脚本和环境可以先准备，正式测试时记录 A 提供的功能联调版本及实际部署的提交号。

### 修复工具和准备环境

- [ ] **H1 · P1 · 看板已复现，上报经代码核对**　同一教师两个独立登录会话首次打开看板，484 毫秒内分别收到 `200` 和 `429`。[看板和上报接口][obs]都按用户计数。改为按会话计数，分别验证 API-46 每秒 1 次、API-47 每秒 5 条，同账号的两个会话互不占用额度。
- [ ] **H2 · P1 · 代码核对**　[对账脚本 C7][reconcile]只取轮次第一页，默认最多 20 轮，且只比较总数。轮次和答案都要翻到最后一页。将压测端收到的成功 `answerId` 去重，与数据库逐条核对，列出缺失、多出和重复记录。用超过 20 轮的数据自测，再用总数相同但 ID 不同的样例验证脚本能报错。请求失败或跳过要明确标出。
- [ ] **H3 · P1 · 自测准备**　[现有负载工具][load]已覆盖连接与心跳。补上正式作答、举手和接收教师浏览器绘制确认的脚本，先用小样本跑通。检查[反向代理转发的来源地址][proxy]，确认登录限流使用可信入口识别的客户端地址。
- [ ] **H4 · P2 · 部署复现**　在干净环境验证双实例启动和备份恢复，记录版本、配置、命令与恢复前后的对账结果。

### 组织故障演练、压测和系统验收

原 A3 的故障演练由 H 接手，分为 H5 和 H6 两项。

- [ ] **H5 · P1 · 故障续课与恢复 I10**　在答案已持久化、通知尚未发出时停掉对应实例，另做一次断网重连。分别从节点故障发生、网络恢复开始计时，直到客户端重新订阅且课堂状态一致，两项均应在 30 秒内完成。核对原回执、轮次、队列、事件序号和统计，检查连麦状态能否恢复。
- [ ] **H6 · P1 · 消息中断与缓存重建 I11**　分别演练 RabbitMQ 中断恢复、重复通知和测试 Redis 缓存重建。确认另一实例能补齐已提交事件，消息服务恢复后待发送记录清零，教师统计与数据库一致，重复通知不会重复计数。
- [ ] **H7 · P1 · 正式压测**　由 H 组织、执行并分析结果。1 名教师、200 名学生在线，每轮由 200 名不同学生在 1 秒内发起作答，重复 100 轮，累计至少 20,000 份有效作答。重复请求和无效请求单列。使用 E2 的教师浏览器绘制确认测量答题与举手延迟。
- [ ] **H8 · P1 · 数据对账**　分别核对正式压测和故障演练中的成功回执。用 H2 的脚本遍历全部轮次，逐条核对唯一答案和对应事件。目标是已确认成功的答案零丢失。将缺失、多出、重复记录及未完成的检查单独列出。
- [ ] **H9 · P2 · 系统验收报告**　汇总 A 的功能联调记录和 H 的系统测试结果，按指标列出目标、实测值、是否达标和待修复项。附测试环境、提交号、运行命令、原始样本、故障时间记录和对账差异。未测项目标明待验证，修复后由 H 更新复测结论。

**性能目标**　答题到教师统计绘制 P99 低于 1,000 毫秒，举手到教师提示绘制 P99 低于 300 毫秒。由同一控制器用单调时钟记录发起与浏览器绘制确认，按耗时升序取第 `ceil(0.99 × 样本数)` 个值。演示看板的抽样数据单独保留。正常负载和故障样本分开汇报，附样本量、P50、P95、P99、最大值和错误率。

## C 实时通信

- [ ] **C1 · P1 · 自测准备**　保留已修复的[订阅并发回归用例][dispatcher]。模拟新订阅在序号 5 的回调执行期间加入，确认不等事件 6 就能收到 5。补测空可见批次推进游标、重复通知不重复计数、`4408` 后重读快照再订阅。
- [ ] **C2 · P1 · 自测准备**　用固定事件检查 `stats.updated` 的合并推送，核对轮次和覆盖序号。给出消息中断后如何查看待发送记录、恢复后如何确认补齐的操作步骤。将步骤交给 H，用于跨节点切换和消息中断演练。

## E 教师端

- [ ] **E1 · P1 · 自测准备**　补齐[教师端验收脚本][teacherSmoke]中的作答和统计断言，题库或轮次接口返回 `404` 时明确判失败。用 B3 的样例模拟逆序发布，确认旧题推送不会覆盖当前题。保留账号切换、分页人数和离线通知的回归用例。
- [ ] **E2 · P1 · 自测准备**　让[教师页面][live]在统计和举手队列实际绘制后发出确认。一次刷新覆盖多份答案时，按课堂序号关联每份回执首次出现的画面。向 H 提供确认消息样例，供正式压测计时使用。

## G 回放与诊断

- [ ] **G1 · P1 · 自测准备**　沿用[回放样例][replay]，列出开题、作答、公布前后、点名和文字消息的事件序号以及师生各自能看到的内容。分别从头回放和从最近快照补齐，确认同一序号下状态一致，学生在公布前看不到标准答案。
- [ ] **G2 · P1 · 自测准备**　保留 0、4、5 份样本和 59%、60%、79%、80% 的诊断边界测试。验证未作答不算错、分母为空时返回 `null`，并给出两次测验的共同作答名单、正确率和百分点变化。

## A 整体功能联调与代码检查

**A 负责检查各成员的提交，验证各模块接起来能否跑通一堂课。** 发现问题时，给对应负责人提供代码位置和复现步骤，修复后再验证。

### 先检查代码，再复测修复项

- [ ] **代码检查**　拉取 `main`，按提交查看改动，重点检查前后端字段、接口约定、权限、事务边界和事件顺序。核对相关测试和构建结果，检查本次改动有没有影响其他模块。

- [ ] **F1–F3**　用浏览器连接真实后端，模拟 `503` 后立即切题。第二轮自动提交 0 次，查询本人答案为空，学生可以手动答题。再测账号隔离和历史回放，主动离开者可以回放，被移出者不能访问。
- [ ] **B1、B2 · I02–I04**　同一键、同一答案向两个实例并发提交 100 次，应有 1 次 `201`、99 次 `200`，所有 `answerId` 相同，数据库只有 1 条答案和 1 条 `ANSWER_ACCEPTED` 事件。再测多选换序、同键改答、换键改答和截止后重试。
- [ ] **B3、C2、E1**　逆序发布时对照快照、API-31、`stats.updated` 和教师页面。四处都应对应甲题、显示 1 人，统计序号覆盖该答案。
- [ ] **D1、D2 · T10**　确认点名后师生页面、快照、回放中的旧等待项同步消失。用两个浏览器验证直连、强制 TURN 中继、拒绝麦克风、超时转文字和信令权限。
- [ ] **H1**　用两个独立会话打开教师看板，验证数据正常显示、上报成功，两个会话互不占用额度。

### 检查公共后端和跨模块数据一致性

- [ ] **A1 · T03**　让作答、人工截止、自动截止和结课并发，按取得课堂写锁后的服务端时间判定。轮次只关闭一次，`ROUND_CLOSED` 先于 `ROOM_ENDED`。模拟事务回滚，确认答案、幂等结果、事件和待发送记录一起回滚，课堂序号不空跳。
- [ ] **A2 · T09、I08、I09、I18**　在[读取快照][snapshot]期间提交答案，从 `throughSeq` 继续订阅。确认同一答案只生效一次、公布前学生的 `isCorrect` 为空、空可见批次仍推进游标、`4408` 后可重读快照恢复。
- [ ] **A4 · P2**　更新 [README][readme] 的项目进度，修正[模块交接表][handoff]里“B 未实现”的旧描述。核对事件保留边界，验证旧游标失效后的恢复，整理功能联调记录。

### 跑通一堂课并把结果交给 H

| 场景 | 操作与通过条件 |
| --- | --- |
| 1. 一堂小课 | 1 名教师、5 名学生开题，第 6 名学生开题后加入，能看题但本轮不能答。5 人全答、3 人答对，参与率 100%，正确率 60%。可用[答题脚本][answerSmoke]准备数据。 |
| 2. 二测和回放 | 检查推荐题、同知识点新题和共同样本。二测 6 人全答，原 5 人中 4 人答对，新同学也答对。全班答对 5/6，共同样本是 5 人，正确率从 60% 到 80%，提高 20 个百分点。两轮诊断共 11 份、8 份正确。按 G1 对照师生回放，核对题目、答案、队列和文字。 |

**A 交给 H 的功能联调记录**　按任务编号标注通过、待修复或待验证。未通过时附实测提交号、复现步骤、预期和实际结果，以及相关的 `roomId`、`roundId`、`requestId`、`roomSeq` 或 `answerId`。涉及日志或截图时先脱敏。

[commit]: https://github.com/Handsome238/interactive-classroom/commit/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4
[plan]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/docs/spec/project-plan.docx
[spec]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/docs/spec/interface-spec.docx
[studentHome]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/frontend/src/features/student/StudentHome.vue#L49
[draft]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/frontend/src/features/student/StudentRoomPage.vue#L53-L55
[submit]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/frontend/src/features/student/StudentRoomPage.vue#L98-L112
[retry]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/frontend/src/features/student/state/answer-submit.ts#L107-L143
[limit]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/answer/AnswerController.java#L28-L36
[normalize]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/answer/AnswerService.java#L41-L45
[latest]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/answer/RoundRepository.java#L186-L189
[snapshotRound]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/question/RoundViews.java#L31-L39
[invite]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/interaction/application/InteractionService.java#L115-L132
[obs]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/observability/ObservabilityController.java#L31-L45
[reconcile]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/tools/reconcile.mjs#L280-L310
[load]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/tools/load-driver.mjs
[proxy]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/infra/nginx/default.conf#L23-L26
[snapshot]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/main/java/edu/classroom/classroom/RoomSnapshotService.java#L27-L38
[readme]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/README.md#L9
[handoff]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/docs/module-handoffs.md#L16
[dispatcher]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/backend/src/test/java/edu/classroom/realtime/application/RoomWakeupDispatcherTest.java
[teacherSmoke]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/tools/smoke-teacher.mjs#L155-L156
[live]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/frontend/src/features/teacher/state/live.ts
[replay]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/docs/test-reports/g-replay-sample.md
[answerSmoke]: https://github.com/Handsome238/interactive-classroom/blob/0c70ed7cb2a0ced5429b029eeff5a27fa13ea5e4/tools/smoke-answers.mjs
