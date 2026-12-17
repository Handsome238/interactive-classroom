# E 教师端交接与验收报告

**2026-12-17 · main 基线 fa3fb6d · E 教师端交接版**

**结论：教师端可以交接，整堂课验收尚未通过。** 真实课堂已验证建课、成员管理、语音直连与文字、断线恢复、诊断空态、看板、结课及回放。B 的题库和轮次接口仍返回 HTTP 404，未能用真实学生答案验收统计、诊断和二次测验。当前结果不能用于宣称 200 人性能达标。

依据为 [项目计划书](spec/project-plan.docx)、[接口报告](spec/interface-spec.docx)、[OpenAPI](spec/openapi.json)、[接口交付清单](module-handoffs.md) 和 [团队验收清单](reviews/2026-12-14-team-priorities.md#L43)。本报告更新 [E 早期验证记录](test-reports/e-member-step2.md) 中的功能进度，不修改后端接口交付状态。

## 1. 从哪里接手

教师登录后进入 `/teacher`，新建或进入课堂。控制台位于 `/teacher/rooms/:roomId`，回放入口在教学工具栏。

| 场景 | 操作与代码入口 | 关键行为 |
|---|---|---|
| 开课与点名 | [教师首页](../frontend/src/features/teacher/TeacherHome.vue) → [控制台](../frontend/src/features/teacher/RoomConsolePage.vue) | 课堂列表按页面实例隔离，幂等键按用户区分。先取齐成员并去重，每屏显示 20 人，统计与点名使用全量名单。 |
| 选题与发题 | [知识点与题库](../frontend/src/features/teacher/components/QuestionBank.vue) → [轮次与统计](../frontend/src/features/teacher/components/TeachingPanel.vue) | 支持单选、多选、判断，修订保留版本，停用采用归档。选题后设时长和乱序，创建轮次，再发布、截止、公布。 |
| 统计与恢复 | [实时会话](../frontend/src/features/teacher/state/live.ts) · [统计视图](../frontend/src/features/teacher/components/StatisticsView.vue) | 控制台和互动面板共用一条连接。完整快照按轮次、throughSeq、generatedAt 判断新旧，推送不足时以 minSeq 补读。多选次数与提交人数分列，无分母显示“—”。 |
| 诊断与二测 | [教学面板](../frontend/src/features/teacher/components/TeachingPanel.vue) | 查看规则版本、分类、样本、原因和推荐题。用已公布原轮次、同知识点未使用且未归档的新题建二测。公布后查看共同样本和百分点变化。 |
| 结课复盘 | [回放页](../frontend/src/features/replay/ReplayPage.vue) · [历史状态](../frontend/src/features/replay/replay-state.ts) | 共用播放、暂停、倍速和事件定位。教师按历史快照与后续事件还原已交人数，查看队列和文字，不录制音频。 |

## 2. 接口对照与验收边界

HTTP 前缀为 `/api/v1`，实时入口为 `/ws/v1`。教师请求集中在 [requests.ts](../frontend/src/features/teacher/api/requests.ts)。以下按业务范围列出依赖，学生提交与加入由学生端发起。

| 计划书 | 接口与协作方 | 本轮结果 |
|---|---|---|
| FR01、FR02 | A · API-01～04、12～22 | 师生登录、建课、开课、加入、成员和结课实测通过。身份切换的旧响应隔离、快照竞争和移出由自动化测试覆盖。 |
| FR03 | G · API-05/06，B · API-07～11 | 真实知识点新增成功。GET /questions 返回 404，题目创建、修订和归档仍需 B。 |
| FR04～06 | B · API-23～32，C/F · 统计推送和学生作答 | GET /rooms/{roomId}/rounds 返回 404。前端模拟流程通过，未验证真实开题、资格冻结、提交、截止、公布、统计和明细。 |
| FR07、FR08 | D · API-33～40 | 举手、邀请、接受、WebRTC 直连、转文字、结束、直接点名、拒绝及撤回均实测。使用浏览器虚拟音频设备，未检验真人听感或强制 TURN。 |
| FR09、FR10 | A/C/F/G · API-22、41～43 | 同节点断线重连和文字回放实测通过。跨节点课堂 HTTP 由 TwoNodeClassroomIT 覆盖，浏览器跨节点恢复未验。 |
| FR11、FR12 | G · API-44/45，B · 题目及轮次 | 真实诊断空态返回 200。非空诊断、配对比较和历史作答使用固定样例测试，见 [G 样例](test-reports/g-replay-sample.md)。 |
| FR13、FR14 | H · API-46/47、部署和压测 | 看板读取、HAND_RENDER 和 RECOVERY 上报返回 200。ANSWER_RENDER 及正式 P99 待真实作答链路和同一控制器采样。 |

## 3. 测试证据

| 检查 | 本次执行结果 | 覆盖范围 |
|---|---|---|
| npm run api:check | 通过 | OpenAPI 与生成类型一致，不能证明服务已部署 |
| npm run build | 通过 | vue-tsc 和 Vite 生产构建 |
| npm test | 18 个文件，91 项通过 | 前端全项目，含 25 人分页、迟到响应、版本冲突、统计去重、二测条件、空样本、回放和共享会话 |
| Maven verify | 193 项单元测试、67 项 MySQL 集成测试，失败、错误、跳过均为 0 | 后端全项目。含 DiagnosticsIT 5 项、RetestComparisonIT 3 项、ReplayIT 5 项、ReplaySampleIT 2 项、TwoNodeClassroomIT 2 项 |
| Chrome 模拟接口 | 通过 | 建题、选题、开题、60% 正确率、明细、截止、公布、推荐题、二测比较、看板和回放入口。仅验证页面逻辑。 |
| Chrome + Spring Boot + MySQL | 可用接口通过，B 的两个列表请求受阻 | 1 个教师浏览器、1 个学生浏览器、24 个额外学生 HTTP 会话。共 25 人加入，非 25 个并发在线浏览器。 |

### 真实课堂对账

临时课堂 `190fb855-cb78-422e-b078-72e73f1206b2`。首次显示 20 名成员时直接选中第 25 人并发送邀请，撤回后展开列表为 25 人，总人数保持 25。主动关闭教师 WebSocket 后重新订阅，仍显示 25 人，恢复样本上报成功。回放末尾显示本次文字，定位到序号 1 后该文字消失。

MySQL 的 room_event 共 39 行、39 个不同序号，最小 1、最大 39，未发现缺号或重复。包含 25 条加入、10 条通话状态、1 条举手、1 条文字、开课和结课各 1 条。以下为测试库清理前的核对记录，复跑会生成新课堂。

| 事件序号 | 实测状态 |
|---|---|
| 1～3 | 开课、首位学生加入、举手 |
| 4～10 | 邀请、连接、双方 ACTIVE、转文字、发送消息、结束互动 |
| 11～12 | 直接点名，学生拒绝 |
| 13～36 | 其余 24 名学生加入 |
| 37～39 | 分页外点名、撤回、结课 |

### 异常及处理

- 初次未配置实时媒体服务时，rtc-config 返回 503。配置回环 STUN 后，双方在虚拟设备下达到 ACTIVE。该结果不覆盖 TURN 中继。
- 初轮观察到通话更新 409。后续记录到双方同时发送 CONNECTED 时一方收到 VERSION_CONFLICT，现有组件重读后返回 200，双方进入 ACTIVE，随后切换文字和结束均返回 200。初轮缺少动作日志，无法确证同因。
- B 的 API-07～11、23～32 共 15 项在 [api-status.json](api-status.json) 仍标记待实现。实测 404 的是两个列表端点，未对其余接口逐一判定 HTTP 状态。测试脚本单列 BLOCKED B，不能以脚本退出码代替整链路通过。

## 4. 如何复跑

本次环境为 Windows、Node 24.18.0、Chrome、Playwright 1.62.1、JDK 21.0.7、MySQL 8.0.46。项目要求 JDK 17，本次仅为本机验证使用 `-Denforcer.skip=true`。MySQL 使用独立数据目录和回环端口 33479，集成测试库 classroom_it 与浏览器演示库 classroom_demo 分开。未使用原有 3306 实例。

1. **前端检查。** 在 frontend 执行 `npm run api:check`、`npm run build`、`npm test`。
2. **后端检查。** 按 [测试说明](testing.md) 配置独立临时库的 CLASSROOM_TEST_DB_URL、CLASSROOM_TEST_DB_USER、CLASSROOM_TEST_DB_PASSWORD。进入 backend，使用 JDK 17 执行 `.\mvnw.cmd -B -ntp -Pintegration verify`。不要指向业务库。结果在 target/surefire-reports 与 target/failsafe-reports。
3. **浏览器验收。** 使用独立的本机演示库，启用 SEED_ENABLED，SEED_STUDENT_COUNT 至少为 25，配置教师与学生演示密码。启动后端及前端代理后，从仓库根目录执行下方命令。脚本会创建课堂、知识点和测试互动记录。

本轮后端 HTTP 端口 18087，APP_ALLOWED_ORIGINS 为 http://127.0.0.1:18443，仅本机 HTTP 使用 APP_COOKIE_SECURE=false。APP_RTC_STUN_URLS 为 stun:127.0.0.1:33478，由脚本提供回环响应。无 Docker，关闭 app.realtime 的 outbox-enabled、rabbit-listener-enabled、redis-enabled，保留补偿巡检。看板可降级为本地窗口，此环境不验证 RabbitMQ、Redis 或双实例故障切换。

```powershell
# 终端一，从仓库根目录启动开发代理
$env:API_PROXY_TARGET = 'http://127.0.0.1:18087'
Set-Location frontend
npm run dev -- --port 18443

# 终端二，在仓库根目录运行。使用与临时后端一致的两个 SEED 密码环境变量
# 需要本机 Chrome 和可由 Node 解析的 playwright 包，可通过 NODE_PATH 指向外部依赖目录
$env:E_TEST_URL = 'http://127.0.0.1:18443'
node tools/smoke-teacher.mjs
```

## 5. 解除阻塞后的签收条件

| 顺序 | 负责人及操作 | 通过标准 |
|---|---|---|
| 1 | B 交付 15 项接口，E/F 联调真实课堂 | 5 人开题后第 6 人加入，只能看本题。原 5 人全部提交，3 人答对。教师无需刷新看到参与率 100%、正确率 60%，公布前学生看不到标准答案。核对明细、重复提交与截止竞争。 |
| 2 | E/G/F 在同一课堂完成诊断、二测和回放 | 同知识点换新题，原 5 人中 4 人正确，第 6 人也正确。全班 5/6，配对 5 人，60% 到 80%，提高 20 个百分点。无共同样本时比率为空。按公布前后序号核对历史状态。 |
| 3 | C/D/E/F/H 在完整部署验收 | 验证 TURN、拒绝麦克风、切换实例、消息重复与中断、缓存恢复。1 教师与 200 学生使用同一控制器，从发起到教师完成绘制测量。作答 P99 目标低于 1 秒，举手 P99 目标低于 300 毫秒，故障样本分开记录。 |

以上三项保留待验。补录实际版本、课堂编号、请求编号、样本量及结果后再作最终签收。
