# E 教师端交接与验收报告

## 2026-12-31 · 逆序发题复测通过

教师先建甲再建乙，先发乙再发甲。甲的开题快照停在序号 17，学生在序号 18 提交。API-22 快照、API-31 统计、`stats.updated` 原始推送和教师页面都显示甲题 1 人。再注入乙题迟到的推送，页面仍显示甲。浏览器脚本已将收到正确轮次和序号的推送列为通过条件。

六人二测、8 个回放位置和学生公布前的可见性均通过，详见[功能联调记录](test-reports/a-integration-2026-12-31.md)。

## 历史记录

- [12 月 29 日首份作答早于开题快照的修复与回归](test-reports/e-teacher-first-answer-2026-12-29.md)
- [12 月 24 日教师回放修复、六人课堂与绘制确认复测](test-reports/e-teacher-replay-2026-12-24.md)

## 2026-12-19 · E1 / E2 本轮交接

[12 月 18 日任务清单](reviews/2026-12-18-team-priorities.md#e-教师端) · 联调后端 `37c8652` · 绘制确认 `da6ba6c` · 浏览器用例 `d2711b1`

**E1 教师页自测通过，E2 已提供逐帧确认与回执匹配工具。B3/C2 仍需复测。** 题库和轮次接口已可用。逆序发布时服务端推送了上一题的统计，教师端过滤后通过 API-31 显示当前题。该结果只覆盖教师端，不能据此签收四处统计一致或正式性能达标。

### 给 A、B、C 的复现记录

使用本机单实例 Spring Boot、独立 MySQL 8.0、Chrome 和 Playwright。沿用下文第 4 节的临时环境，保留补偿巡检，未启动 RabbitMQ 和 Redis。课堂 `c3c3b2ac-142f-4f35-9ce5-6e0dbbfec6e8`。先建甲再建乙，发布乙并截止，再发布甲。唯一有资格的学生在甲提交正确答案。回执 `8bf31af0-9bf8-47ad-874e-501810d95e5a`，roomSeq 为 18，公布前学生 isCorrect 为空。

| 观测位置 | 预期甲题 1 人、序号至少 18 | 结论 |
|---|---|---|
| API-22 快照、API-31 统计 | 甲 `97890765-38cc-4bbb-9e23-55057a81d2e0`，1 人，参与率与正确率均 100% | 通过 |
| 原始 stats.updated | 乙 `50a3e41d-13a9-4610-b1c4-f67959bd330c`，序号 15、17、18 都是 0 人 | **B3/C2 待修复或复核** |
| 教师实际页面 | 甲显示 1/1、正确率 100%，明细正确。再注入覆盖序号更大的乙题旧推送，页面仍为甲题 1 人 | E1 通过 |

[浏览器脚本](../tools/smoke-teacher.mjs) 还验证了 25 人名单、翻页前点名第 25 人、重连、举手、虚拟音频直连、文字和回放。账号切换的第二个教师、离线通知及合并帧用模拟数据，未计入真实课堂结果。单独向请求助手注入题库和轮次 404 均触发断言失败。当时脚本将 B3/C2 记为警告。12 月 31 日已完成四处复核。

### 给 H 的绘制确认协议

在教师页导航前调用 [trackTeacherPaints](../tools/teacher-paints.mjs)。页面在动画帧读取当前有布局的统计区和举手队列，下一帧通过 window 的 `classroom:teacher-painted` 事件发送 detail。该方式以浏览器渲染机会近似绘制完成，不能测量物理屏幕出光。保持教师页前台，打开当前轮次的统计页。后台、隐藏区域和旧轮次不计入。

本轮两条真实消息如下。frameAt 是浏览器帧时钟，仅用于定位画面。

```json
[
  {"roomId":"c3c3b2ac-142f-4f35-9ce5-6e0dbbfec6e8","kind":"ANSWER_RENDER","roundId":"97890765-38cc-4bbb-9e23-55057a81d2e0","throughSeq":"18","submittedCount":1,"frameAt":25972.2},
  {"roomId":"c3c3b2ac-142f-4f35-9ce5-6e0dbbfec6e8","kind":"HAND_RENDER","handId":"430684cb-8a08-46e6-ac8c-54b2b9eb8f5a","queueSeq":"3","raisedAt":"2026-12-19T13:40:55.931Z","frameAt":3788.06}
]
```

```js
import { trackTeacherPaints } from './teacher-paints.mjs'
const lookup = await trackTeacherPaints(teacherPage) // 在 goto 前安装
// 预先准备登录态、CSRF 和请求体，每份请求各保存自己的起点
const startedAt = performance.now()
const receipt = await submit() // 返回 API-29 或 API-33 的 data
// 待控制器收齐绘制确认后逐条查询，允许 HTTP 回执晚于画面
const result = lookup(roomId, receipt, startedAt)
```

- 作答按 roomId、roundId 取首次 throughSeq ≥ roomSeq 的帧，序号以 BigInt 比较。举手按 roomId、handId、queueSeq 精确匹配。模拟三份回执 19、20、21 均首次匹配 throughSeq 21，控制器 receivedAt 同为 27297.212 ms。
- durationMs 由同一 Node 控制器的 receivedAt 减发起时刻。未命中时返回 undefined，等到超时再记为缺失，不能填 0。重复与无效请求由 H 单列。API-47 看板限频抽样不参与正式计时。
- 此次单机单样本作答 1936.03 ms，举手 1106.90 ms，均高于目标数值。当前环境依赖补偿巡检，未执行 200 人 × 100 轮负载，不能计算正式 P99。H 应在完整部署下另测。

### 本轮复跑

在 frontend 执行 `npm run build` 和 `npm test`，构建通过，18 个文件 91 项通过。在根目录执行 `node --test tools/teacher-paints.test.mjs`，2 项通过。按下方第 4 节配置独立环境，运行 `node tools/smoke-teacher.mjs`。脚本会写入演示数据，需使用专用测试库。

---

## 历史记录 · 2026-12-17 · fa3fb6d

以下接口缺失与测试结论只对应当时版本。最新状态见上方 E1/E2 记录。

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
