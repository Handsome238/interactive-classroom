# 在线互动课堂 · 八人联调与阻塞清单

2026-12-14　|　[main · 0e52a99](https://github.com/Handsome238/interactive-classroom/commit/0e52a990875a53df7f649197976c7003b03d23bd)

**B、E 先打通发题、作答和统计。F、C 同步修复跨轮重试、账号数据残留和重连漏通知。**

## 先看分工

| 优先级 | 成员 | 先做什么 |
|---|---|---|
| P0 | B · 题库、轮次与作答 | 先交付发题、作答和统计接口 |
| P0 | E · 教师工作台 | 隔离教师数据，做出发题和统计页 |
| P0 | F · 学生端与共享通信 | 阻止旧答案发到新轮次，隔离草稿 |
| P0 | C · 实时通信与可靠恢复 | 修复新订阅错过最后一条通知 |
| P1 | A · 公共后端与集成 | 把现有公共组件接进真实答题流程 |
| P1 | D · 举手、点名与连麦 | 处理点名后还在排队的学生 |
| P1 | G · 回放、诊断与二次测验 | 核对回放状态和二测共同样本 |
| P1 | H · 部署、观测与验收 | 修正会话限流和压测对账 |

- **P0**　核心流程、数据隔离或可靠恢复受阻，立即处理。
- **P1**　可并行做，完整演示或正式验收前完成。
- **P2**　不挡首轮联调，交付前收尾。

本地 182 项后端单元测试、64 项 MySQL 集成测试、73 项前端测试，以及生产构建和契约检查均通过。该提交的 GitHub 双实例检查也已通过。

页面问题用 Chromium 加模拟接口复现。点名和看板使用真实 HTTP 与 MySQL，漏通知使用并发组件测试。完整答题、双向音频和正式压测仍待联调。

群里反馈请写明负责项、提交号、已验证结果和还在等谁。

## B · 题库、轮次与作答

当前 47 项 HTTP 契约中，32 项已有入口。剩下 15 项归 B，直接影响 E 发题、F 提交、G 诊断和 H 压测。

- [ ] **P0　先打通建题和发布**　先接 API-08 创建题目、23 创建轮次、26 发布和 25 个人视图。建题关联 G 的知识点，建轮次时绑定题目版本，开题时冻结学生名单和个人选项顺序。同一课堂只允许一轮作答进行中。
- [ ] **P0　交付答案回执和统计**　接 API-29 提交、30 查本人答案、31 统计。与 A 共用课堂锁，答案、幂等结果、事件和待发记录同事务提交。实现 C 预留的 RoundStatisticsProvider，让教师能收到统计。
- [ ] **P0　处理截止和公布**　接 API-27、28 和自动截止。取得课堂锁后再读数据库时间，到达截止时刻就拒绝新答案。先核对已成功的请求，截止后重试仍返回原回执。公布前学生看不到标准答案和判分。
- [ ] **P1　补齐其余 6 项**　补 API-07、09～11、24、32，覆盖题库查询、版本修订、归档、轮次列表和作答明细。与 G 校验二测来源，与 C 验证答题限流和统计缓存重建。

**验收**　两节点重放同一答案 100 次，只有一条答案和一个作答事件。改答被拒绝，统计覆盖回执的 roomSeq。把样例课堂交给 E、F。

[接口交接表](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/module-handoffs.md) · [统计接入点](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/realtime/application/RoundStatisticsProvider.java) · [课堂写锁](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/shared/transaction/ClassroomWriter.java)

## E · 教师工作台

请求函数已有，控制台仍把发题、统计、诊断、看板和回放列为“后续接入”。可以先按契约做页面，等 B 提供真实数据再联调。

- [ ] **P0　退出后清掉上一位教师的课堂**　同一标签页从教师甲切到乙，仍显示甲的加入码，乙登录后没有重新请求课堂列表。按用户隔离缓存，退出时清空，并阻止旧请求回写。
- [ ] **P0　让教师能完成一轮操作**　接知识点、建题选题、发布、提前截止、公布与统计图。教师页复用 F 的共享连接，只用更新的统计快照展示人数、正确率和选项分布。统计过旧时用 minSeq 查询。
- [ ] **P1　统一页面状态和人数**　模拟开课时，控制台显示“未开始”，快照却显示课堂已开始。整份安装快照，写操作后同步轮次与序号。25 人课堂翻页前后显示 20→25，点名名单也只含已加载成员。区分全班总数和已加载数。
- [ ] **P1　接好已有后端功能**　和 G 接诊断、推荐题预览、二测比较和教师回放。和 H 接只读看板及绘制上报，缺样本时显示“尚无样本”。

**验收**　切换教师无旧数据。教师不刷新即可看见作答和在线变化，结课不再显示开放题。翻页不改变总人数，能直接点到第 25 人。

[控制台](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/teacher/RoomConsolePage.vue) · [快照与人数](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/teacher/state/room-console.ts) · [课堂缓存](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/teacher/state/rooms.ts) · [教师首页](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/teacher/TeacherHome.vue)

## F · 学生端与共享通信

浏览器使用模拟接口复现了跨轮重试和账号间草稿残留。已确认请求发错了轮次，是否会入库要等 B 的接口接通后验证。

- [ ] **P0　把重试固定在原来的课堂和题目**　第一轮选 opt_a，提交返回 503。等待重试时切到第二轮，旧选项和原键被发往第二轮。提交时固定用户、课堂、轮次、选项和键。切题、退出、卸载时终止旧任务，迟到回执不能改新题。
- [ ] **P0　草稿按用户隔离**　同一标签页中，学生甲选完未交，退出后学生乙加入同一轮，甲的选项仍被勾选。草稿键加入 userId，身份变更时清理。刷新后先核对原轮回执，再决定是否按原键重试。
- [ ] **P0　把实时统计交给教师页**　共享连接未处理 stats.updated 和 presence.changed。模拟学生离线后，教师页面仍显示在线。把两类消息转给 E，不推进事件游标。HTTP 重试遵守 Retry-After。
- [ ] **P1　修复学生回放入口和首屏**　首次打开回放，目标为 9、已应用为 0，未请求快照。open 设置的加载标记让 seek 直接返回。拆开加载状态，首页补历史课堂入口，和 G 补播放控制。

**验收**　旧轮失败后切题，新轮收到 0 次自动提交。切账号无旧选项。无需拖动即可看到回放首屏，主动离开后仍可进入历史回放。

[课堂页](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/student/StudentRoomPage.vue) · [重试](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/student/state/answer-submit.ts) · [共享连接](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/shared/realtime/room-connection.ts) · [回放页](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/replay/ReplayPage.vue)

## C · 实时通信与可靠恢复

旧清单中的补发阻塞、跨实例在线通知和测试隔离已有修复。本轮发现新的并发问题，可能让刚重连的页面一直停在上一条事件。

- [ ] **P0　复现注册与通知交错的情况**　假设新连接已读到序号 4。让旧订阅收到序号 5，暂停其回调。此时注册第二个监听者，再放行回调。实测数据库和房间记录的上界都是 5，新监听者收到 0 次通知。补偿巡检后仍为 0，模拟发送序号 6 才被唤醒。
- [ ] **P0　让新连接自行追到最新序号**　分发器先复制名单，再执行回调，完成后才更新房间上界。期间加入者可能两边都错过。建议注册后重新读取已提交上界并取较大值，或显式跟踪正在分发的上界。保持锁外回调，避免旧死锁复发。
- [ ] **P1　接通统计和断线补齐**　与 B 核对统计提供器和 100 毫秒合并推送，与 F、E 验证教师收到统计和在线变化。模拟通知重复、消息中断、空可见批次和 4408 重装快照，核对恢复后游标。

**验收**　固定并发顺序做回归测试。最后一条通知发送期间加入的连接，即使此后无人操作也能追到 5。旧连接可继续确认，慢连接仍受缓冲上限保护。

[通知分发器](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/realtime/application/RoomWakeupDispatcher.java) · [订阅入口](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/realtime/api/RoomWebSocketHandler.java) · [补偿巡检](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/realtime/application/MissingEventReconciler.java)

## A · 公共后端与集成

登录、加入限流、课堂和快照已有实现。这次没有发现需要 A 单独修复的 P0 问题。先和 B 确认共用的代码入口和联调样例。

- [ ] **P1　和 B 确认公共写入规则**　对齐课堂写锁、服务端受理时间、幂等校验、事件追加与数据库迁移。明确 B 负责作答和自动截止，A 负责结课时调用关闭逻辑。复用现有 RoundClosure 和 RoundViews，避免两套状态判断。
- [ ] **P1　B 接通后验证并发边界**　让提交、人工截止、自动截止和结课竞争同一课堂锁。核对通过的回执都能查到，轮次只关闭一次，关闭事件排在结课前。模拟事务回滚，确认没有残留答案、事件或待发记录。
- [ ] **P1　和 C、G、F 核对权限与快照**　同一轮分别以教师、学生、主动离开和被移出者查看。读取快照的同时提交一份答案，验证从快照序号补齐后只出现一次。配合 H 核对代理转发后的来源限流。
- [ ] **P2　同步项目现状和保留规则**　更新 README 中过时的进度描述，核对接口状态和迁移编号。与 C、G 商定事件保留边界，清理前验证历史快照和当前轮次都能恢复。

**验收**　提交一份跨模块测试记录，标出课堂、轮次、答案回执和事件序号。离开者保留历史回放权，被移出者不能继续访问，学生不能提前看到判分。

[生命周期](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/classroom/RoomLifecycleService.java) · [快照入口](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/classroom/RoomSnapshotService.java) · [公共约定](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/architecture.md) · [迁移规则](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/database.md)

## D · 举手、点名与连麦

举手与通话接口、师生互动面板已经接入。现在可以独立验证点名、通话、文字和恢复，不需要等答题接口。

- [ ] **P1　统一直接点名与队列邀请**　实测学生先举手，教师再用“直接点名”邀请。此时通话为 INVITED，同一学生仍在 WAITING 队列，拒绝后旧举手也还在。直接点名传入空 handId，服务端跳过了选中操作。
- [ ] **P1　让关联举手随邀请一起变化**　在课堂锁内查找这名学生的等待项，有则关联到通话并标为 SELECTED。把关联信息发给师生两端和 G 的回放。验证拒绝、撤回和超时后，旧等待项不会重新出现，学生可以再次举手。
- [ ] **P1　用两个真实浏览器验证声音**　和 C、H 分别跑直连、强制 TURN 中继、拒绝麦克风和节点切换。验证 30 秒未接释放名额，接受后 20 秒仍未连通则用原 callId 转文字。和 E 验证分页外学生也能点名。

**验收**　记录双方能否互相听见和实际中继路径，另附排队、拒绝、文字替代和重连结果。同一课堂最多一场互动，非通话方收不到私聊内容。

[邀请处理](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/interaction/application/InteractionService.java) · [互动面板](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/interaction/InteractionPanel.vue) · [媒体连接](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/interaction/room-audio.ts) · [验收步骤](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/testing.md)

## G · 回放、诊断与二次测验

知识点、回放、诊断和二测比较的后端入口已具备。先用固定样例和 E、F 对齐展示，等 B 接入后再用真实课堂复验。

- [ ] **P1　给 E、F 一份可复查的回放样例**　选开题、提交、公布前后、点名和文字互动几个序号。分别从头重放和从最近快照补齐，核对同一时刻的题目、答案数、队列和文字。学生看不到当时未公布的标准答案。
- [ ] **P1　补齐两端的回放操作**　当前学生页只有滑块，教师路由还未接入。建议 G 负责共用的播放、暂停、倍速和精确事件定位逻辑，E、F 各接入自己的页面。用超过 1000 条事件的样例验证指定序号能准确到达。
- [ ] **P1　和 B、E 跑真实二次测验**　用已公布的原轮次和同知识点不同题目创建二测。核对推荐题未归档、课堂未使用。统计只取两轮都答过的人，无共同样本时比率为 null。用末页样例核对变化百分点。
- [ ] **P2　把诊断规则与计划书对齐**　样本门槛、60% 和 80% 分界、规则版本目前固定在代码里。按计划书改成配置，并保留 0、4、5 份及各分界两侧的测试。

**验收**　交付师生两套同序号对照结果，以及一组可手算的二测数据。公布前后展示正确，未答者不算错，配对人数与分母一致。

[状态重建](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/replay/RoomStateService.java) · [历史投影](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/replay/RoomStateProjector.java) · [诊断规则](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/knowledge/DiagnosisRules.java) · [回放状态](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/frontend/src/features/replay/replay-state.ts)

## H · 部署、观测与验收

现有报告已覆盖 200 人建连和容器健康变化。仍需在真实浏览器测量统计显示延迟和故障后的续课耗时。

- [ ] **P1　修正会话限流和代理来源**　同一教师的两个会话首次读取看板，421 毫秒内分别返回 200、429。API-46、47 当前按用户计数，契约要求按会话。同步修正两处。代理仍保留客户端传入的来源头。由可信入口重建来源，和 A、C 复核登录限流。
- [ ] **P1　让 100 轮对账可信**　对账脚本 C7 只读第一页轮次，默认最多 20 轮，且只比较总数。遍历轮次和答案的全部分页，用压测端成功回执的 answerId 逐个核对数据库，列明缺失、重复和额外记录。缺页或跳过不能算通过。
- [ ] **P1　先测举手，再测答题和恢复**　现在和 D、E 测举手提示。B 接入后补集中作答、重复请求、消息中断和缓存重建。与 E、F 接 API-47，正式计时从同一控制器发起，直到教师浏览器绘制了覆盖对应序号的统计。
- [ ] **P2　整理可复现的交付包**　补齐干净环境部署、备份恢复和演示脚本。保存提交号、环境、原始样本、错误分类与对账差异。

**验收**　会话独立计数。对账覆盖 100 轮，替换一条回执即使总数不变也能报错。客户端重新订阅并追平状态才算恢复。

[观测接口](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/backend/src/main/java/edu/classroom/observability/ObservabilityController.java) · [来源配置](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/infra/nginx/default.conf) · [对账脚本](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/tools/reconcile.mjs) · [负载脚本](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/tools/load-driver.mjs)

## 全组联调样例与验收目标

下面是建议使用的测试数据和计划书目标，实测结果由各负责人填写。

1. **先跑一堂小课**　A、B、E、F 用 1 名教师和 5 名学生开课。第 6 人开题后再加入，本轮能看题，不能作答。5 人全答，3 人答对。教师应看到参与率 100%、正确率 60%。公布前学生只能看到本人的作答，不能看到标准答案。
2. **再做一次故障续课**　A、B、C、F、H 保留一份成功回执，在提交后、推送前停掉对应实例。客户端连上另一节点后，核对原答案、题目、队列、序号和统计。另测网络中断，分别计时，目标均为 30 秒内。
3. **用同一堂课复盘**　D、E、F、G 完成一次举手、点名和文字互动。二测换同知识点新题，6 人作答，原 5 人中 4 人答对，新同学也答对。二测全班 6 人中 5 人答对，配对样本为 5 人，正确率 60%→80%，提高 20 个百分点。回放定位到公布前后核对。
4. **最后跑正式负载**　H 组织 200 名学生在 1 秒内发起作答，重复 100 轮，至少 2 万份有效作答。正常负载与故障样本分开。答题到教师绘制 P99 低于 1 秒，举手到教师提示 P99 低于 300 毫秒，成功答案零丢失。

[项目计划书](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/spec/project-plan.docx) · [接口文档](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/spec/interface-spec.docx) · [接口状态](https://github.com/Handsome238/interactive-classroom/blob/0e52a990875a53df7f649197976c7003b03d23bd/docs/module-handoffs.md) · [GitHub 检查](https://github.com/Handsome238/interactive-classroom/actions/runs/49010576414)
