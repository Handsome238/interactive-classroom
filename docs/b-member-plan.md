# B 成员工作分析与实施计划

> 角色：B（题库、轮次、作答与统计）
> 分析基线：`interactive-classroom` @ `319e453`（`fix(C): 适配RabbitMQ 4…`）
> 契约版本：接口文档 1.0 / 项目计划书 1.0（与 `docs/spec/*.docx`、`docs/spec/openapi.json` 同版）
> 文档状态：第 0 轮（只做分析与计划，未动业务代码）
>
> **实施状态更新（2026-12-11）**：15/15 接口已实现并通过真实 MySQL 集成测试（69 项集成、161 项单元全部通过）。本文保留为计划与依赖分析，实际完成情况与证据见 [b-progress.md](b-progress.md)、[B 模块验证记录](test-reports/b-member-verification.md)。

---

## 一 结论摘要

1. **我的范围是"从题库到统计"的整条业务主干**：15 个 HTTP 接口（API-07～11、API-23～32）、5 类持久化事件（`ROUND_CREATED`、`ROUND_OPENED`、`ROUND_CLOSED`、`ROUND_REVEALED`、`ANSWER_ACCEPTED`）、5 张表（`question`、`question_version`、`question_round`、`round_eligibility`、`answer`），以及两个跨模块契约（A 的快照读取入口 `RoundViews`、C 的统计推送 SPI `RoundStatisticsProvider`）。
2. **代码量是 0，但地基已经齐了**：仓库里我的两个包只有 4 个文件（`RoundClosure`、`RoundViews` 和两个 `package-info`），15 个接口全部"待实现"；而公共写事务、幂等执行器、事件追加器、错误码、基线表结构、MySQL 集成测试基座、事件权限投影**都已由 A/C 交付**，我不需要自己造这些地基。
3. **约八成工时可以完全自主完成**（21/24 项、10.2/12.4 人日）：题目版本、轮次状态机、资格冻结与稳定乱序、唯一作答与幂等、截止竞争、统计聚合与缓存重建、以及全部单元/MySQL 集成测试，都不依赖任何人的新产物即可编码并自测通过。
4. **剩下约两成不是"等代码"，而是"等接口/等页面/等验收伙伴"**：真正会卡住我的是 G 的知识点正式接口（演示数据来源）与 G 的诊断/比较消费方；E/F 的页面决定我能否做端到端演示；H 的压测决定 P99 指标的最终结论。这三类都可以用"先自测、后联调"的顺序绕开，不需要在开工前空等。
5. **我对外有 3 项"反向依赖"必须先交付**：给 A 的快照投影写入约定、给 C 的统计 SPI 实现与事件 payload 对齐、给 G 的作答事实读取入口。这三项拖一天，A/C/G 就各堵一天。

---

## 二 职责与交付边界

### 2.1 接口清单（15 项，全部"待实现"）

| 编号 | 方法与路径 | 用途 | 我的实现要点 | 特有错误码 |
|---|---|---|---|---|
| API-07 | GET `/questions` | 查询题库 | 默认只返回未归档题目的**最新版本**，按 `knowledgePointId`/`archived` 过滤，游标分页 | — |
| API-08 | POST `/questions` | 创建题目 | 校验正确选项属于 `options`、题型与选项数匹配；`TRUE_FALSE` 固定 `true`/`false` | `OPTION_INVALID` |
| API-09 | GET `/questions/{questionId}` | 读取题目版本 | 不传 `version` 读最新，传 `version` 读指定不可变版本 | — |
| API-10 | PUT `/questions/{questionId}` | 修订题目 | `expectedVersion` 匹配后写入 `version+1`，**历史轮次继续引用原版本** | `VERSION_CONFLICT`、`OPTION_INVALID` |
| API-11 | POST `/questions/{questionId}/archive` | 归档题目 | 只置 `archived`，不删历史版本；重复归档返回当前资源 | `VERSION_CONFLICT` |
| API-23 | POST `/rooms/{roomId}/rounds` | 创建答题轮次 | CREATED/RUNNING 可备题；二次测验校验 `sourceRoundId` 属本课堂+已公布+同知识点+不同题目 | `QUESTION_VERSION_NOT_FOUND`、`RETEST_INVALID`、`ROOM_ENDED` |
| API-24 | GET `/rooms/{roomId}/rounds` | 列出轮次 | 学生不返回 DRAFT；未公布前 `solution=null` | — |
| API-25 | GET `/rooms/{roomId}/rounds/{roundId}` | 个人轮次视图 | 学生选项按个人顺序；未开题轮次对学生返回 404 | — |
| API-26 | POST `.../rounds/{roundId}/open` | 发布题目 | 课堂 RUNNING、无其他 OPEN；**同事务冻结名单、题目版本、`deadlineAt`、选项顺序并追加 `ROUND_OPENED`** | `VERSION_CONFLICT`、`ROUND_ALREADY_OPEN`、`ROOM_STATE_INVALID` |
| API-27 | POST `.../rounds/{roundId}/close` | 提前截止 | OPEN→CLOSED；与自动截止共用同一写锁与判定 | `VERSION_CONFLICT`、`ROUND_STATE_INVALID` |
| API-28 | POST `.../rounds/{roundId}/reveal` | 公布答案 | CLOSED→REVEALED；结课后仍可公布 | `VERSION_CONFLICT`、`ROUND_STATE_INVALID` |
| API-29 | POST `.../rounds/{roundId}/answers` | 提交正式答案 | 事务提交后才成功；同逻辑答案返原回执；改答拒绝；**截止后重试已成功请求仍返原回执** | `ROUND_CLOSED`、`NOT_ELIGIBLE`、`OPTION_INVALID`、`ANSWER_ALREADY_SUBMITTED`、`IDEMPOTENCY_CONFLICT` |
| API-30 | GET `.../answers/me` | 查询自己的作答 | 无记录返回 `answer:null`（200，不是 404）；公布前 `isCorrect=null` | — |
| API-31 | GET `.../statistics` | 读取统计 | 教师专属；`minSeq` 要求缓存至少覆盖该序号，不足则回库重算 | `CURSOR_AHEAD` |
| API-32 | GET `.../answers` | 作答明细 | 按 `acceptedAt,answerId` 稳定分页；学生不可调用 | — |

### 2.2 事件载荷（5 类，必须与 C 的投影逐字段对齐）

| 事件 | payload 顶层字段 | 可见范围 | 易错点 |
|---|---|---|---|
| `ROUND_CREATED` | `round: Round` | **仅教师** | C 对学生会整条丢弃；不要指望学生端能看到备题 |
| `ROUND_OPENED` | `round: Round` | 全体有效成员 | 学生视图 `solution=null`；C 用 `round.options[].optionId` 重排，`optionId` 必须齐全 |
| `ROUND_CLOSED` | `roundId, version, closedAt` | 全体有资格成员 | 只改状态，**不得**带 solution |
| `ROUND_REVEALED` | `roundId, version, solution` | 全体有资格成员 | `solution` 是 `{correctOptionIds, explanation}` |
| `ANSWER_ACCEPTED` | `userId, answer: Answer` | 教师及作答学生 | 学生侧 `isCorrect` 由 C 按 `ROUND_REVEALED` 序号回填，我写的 payload 应给教师真值 |

### 2.3 数据表与迁移

基线 `V001__baseline.sql` 已建好全部 5 张表（含 `uq_one_open_round`、`uq_answer_once`、`(question_id,version)` 主键、`round_eligibility(round_id,user_id,option_order)`）。**我不需要建表**，只需按 `docs/database.md` 的编号段做**索引/约束类**迁移：B 用 **V200～V299**，A 已占用 V101、V102，下一条 A 迁移从 V103 起，互不冲突。

---

## 三 仓库现状盘点（我开工前必须先看清的事实）

| 现状 | 证据 | 对我的含义 |
|---|---|---|
| 15 个接口全部"待实现" | [module-handoffs.md](module-handoffs.md) 第 27–52 行、[api-status.json](api-status.json) | 我是这条链上唯一的空白段 |
| 我的包是空壳 | `question/` 只有 `RoundViews.java`、`package-info.java`；`answer/` 只有 `RoundClosure.java`、`package-info.java` | 需要从零建 `api`/`application`/`domain`/`persistence` 四层 |
| 写事务公共件已交付 | [ClassroomWriter.java](../backend/src/main/java/edu/classroom/shared/transaction/ClassroomWriter.java)（锁 `classroom_writer` 并返回**数据库时间**）、[EventAppender.java](../backend/src/main/java/edu/classroom/shared/event/EventAppender.java)（`last_seq+1`、写 `room_event`+`outbox`，要求 `MANDATORY` 事务） | 截止判定必须用 `lock()` 返回的时间，不能用自己的 `Instant.now()` |
| 幂等执行器已交付 | [IdempotencyExecutor.java](../backend/src/main/java/edu/classroom/shared/idempotency/IdempotencyExecutor.java)：规范化 JSON 哈希、7 天、同键不同内容 409、同事务落库 | 我直接调用，不再自己实现幂等 |
| 错误码已全部就位 | [ErrorCode.java](../backend/src/main/java/edu/classroom/shared/api/ErrorCode.java)：`OPTION_INVALID(422)`、`NOT_ELIGIBLE(403)`、`ROUND_CLOSED(409)`、`RETEST_INVALID(422)`、`CURSOR_AHEAD(409)` 等 | 不新增错误码，避免动契约 |
| A 已为我留好收尾入口 | [RoundClosure.java](../backend/src/main/java/edu/classroom/answer/RoundClosure.java)：结课时把 OPEN 轮次置 CLOSED 并追加 `ROUND_CLOSED`（`version+1`） | 我的 `close` 接口必须与它产生**同样**的字段和版本语义 |
| A 的快照在读我的表 | [RoomSnapshotService.java](../backend/src/main/java/edu/classroom/classroom/RoomSnapshotService.java) 调用 [RoundViews.java](../backend/src/main/java/edu/classroom/question/RoundViews.java) 的 `latestPublished` | 我用 `RoundViews` 的字段和投影规则写库，**开题事件必须在同一事务落库**，否则快照读不到新轮次 |
| C 的投影已按契约写好 | [EventVisibilityProjector.java](../backend/src/main/java/edu/classroom/realtime/application/EventVisibilityProjector.java)：`ROUND_CREATED` 对学生隐藏、`ROUND_OPENED` 清 `solution` 并按 `option_order` 重排、`ANSWER_ACCEPTED` 按公布序号回填 | 我的 payload 少一个字段，C 的 `reorderOptions` 就会抛 `IllegalStateException` |
| C 给我留了 SPI | [RoundStatisticsProvider.java](../backend/src/main/java/edu/classroom/realtime/application/RoundStatisticsProvider.java)：实现 `statistics(roomId, teacher, throughSeq)` 即自动接入 100ms 合并窗口推送 `stats.updated` | 我不实现它，教师端统计就只有轮询、没有推送 |
| C 的限流场景已备好 | [RateLimitScenario.java](../backend/src/main/java/edu/classroom/realtime/domain/RateLimitScenario.java)：`ANSWER_SUBMIT(5,1000ms)` | API-29 应调用它，超出返回 `429 + Retry-After` |
| MySQL 集成基座可用 | [ClassroomIntegrationSupport.java](../backend/src/test/java/edu/classroom/integration/ClassroomIntegrationSupport.java)：`write()`、`data()`、`createRoom()`、`member()`、`seq()`、`events()` | 我可以直接写真实 MySQL 并发测试，不用自己搭环境 |
| 契约检查会拦我 | `node tools/check-contract.mjs` 校验 47 个端点与交接表一致；改状态后必须 `node tools/sync-contract-index.mjs` | 更新 `api-status.json` 后忘了同步，CI 会红 |

---

## 四 依赖分析：哪些自主、哪些要别人的成果

### 4.1 可完全自主完成（约 70%，不阻塞任何人）

| # | 工作 | 为什么不依赖别人 | 自测方式 |
|---|---|---|---|
| 1 | API-07～11 题库五接口 | 表已建；知识点归属只需 `SELECT owner_id FROM knowledge_point`（**表在基线里，读权限已具备**） | `QuestionIT` + 夹具插入知识点 |
| 2 | API-23/24/25 备题与读取 | 只依赖 A 已交付的 `RoomAccess`/`EventAppender` | `RoundIT` |
| 3 | API-26 开题（冻结名单/版本/截止/选项顺序 + `ROUND_OPENED`） | SQL 全部在基线；事件载荷由 C 的投影固定 | `RoundOpenIT` + `RoomSnapshotIT` 复用 |
| 4 | API-27/28 截止与公布 | 与 A 的 `RoundClosure` 同语义 | `RoundIT` |
| 5 | API-29/30 唯一作答、幂等、截止竞争、自动截止任务 | `ClassroomWriter.lock()` 提供 DB 时间；唯一键在基线 | `DeadlineRaceIT`、`RepeatSubmitIT` |
| 6 | API-31/32 统计与明细 | 统计口径在接口文档 5.4/2.5 已闭合，可纯 SQL 重算 | `StatisticsIT`、`StatisticsCacheTest` |
| 7 | 稳定选项乱序 | 纯算法（HMAC + 开题冻结） | 纯单元测试，无需数据库 |
| 8 | 判分规则 | 纯算法（多选全等、单选/判断恰好 1 项） | 纯单元测试 |
| 9 | 迁移 V2xx | 编号段独占 | `DatabaseFoundationIT` 重建空库 |
| 10 | 全部单元 + MySQL 集成测试 | 基座已交付 | `mvnw verify` / `-Pintegration verify` |

**结论**：从今天起我可以连续 7～9 个工作日不向任何人要东西，就能把 15 个接口写成"集成测试全绿"的状态。

### 4.2 需要别人成果的部分（按人或按模块）

| 对象 | 需要什么 | 阻塞性质 | 缺失时我的绕行方案 | 解除条件 |
|---|---|---|---|---|
| **G** | API-05/06 知识点接口（演示数据来源） | **软阻塞**：接口实现不需要它，正式联调/演示需要 | 用测试夹具或 `tools/` 脚本直接插 `knowledge_point` 行，并标注"示例数据"（`docs/database.md` 明确允许 B/G 用夹具） | G 交付 API-06 后改为走 HTTP |
| **G** | 诊断（API-44）、二次测验比较（API-45）**消费我的作答事实** | **反向依赖**：我若不提供稳定读取口径，G 无法开工 | 先交付 `AnswerFacts` 只读查询（按轮次/知识点聚合），供 G 直接注入使用 | 我交付 B-18 后 G 解除阻塞 |
| **G** | 二次测验的 `sourceRoundId` 语义 | 弱依赖 | 我按契约实现校验（属本课堂、REVEALED、同知识点、不同题目），不依赖 G | — |
| **A** | `ClassroomWriter`、`IdempotencyExecutor`、`EventAppender`、`RoomAccess`、`RoomClosure`、快照投影 | **无阻塞**（已交付） | — | 已完成；只需 A 不再改 `RoundClosure` 语义 |
| **A** | 结课顺序：先 `ROUND_CLOSED` 再 `ROOM_ENDED` | 弱依赖（约定） | 我的代码只依赖"OPEN→CLOSED"这一状态事实 | 双方不改顺序 |
| **C** | `RoundStatisticsProvider` SPI、`RateLimitService(ANSWER_SUBMIT)`、事件投影 | **无阻塞**（已交付） | — | 已完成 |
| **C** | 若我要改事件 `payload` 字段 | **强约束**：C 的投影与测试已固定，改字段会连带改 C | 不改字段，只在 payload 内增加**可选**字段并与 C 确认 | 双方同步改 |
| **D** | 举手/连麦要求课堂 RUNNING；结课清理 | 弱依赖 | 我保证 `ROOM_STATE_INVALID` 语义正确即可 | D 联调时确认 |
| **D** | 教师点名界面需要"当前轮次"上下文 | 反向（D 需要我） | API-25 先就给教师可用 | — |
| **E** | 教师端题库编辑、发题、统计图、诊断页 | **端到端阻塞**：我的接口再好，没有页面就没有演示闭环 | 用集成测试 + `curl`/Smoke 脚本自证；页面到位后只做联调 | E 交付 API-07/23/26/27/28/31 对应界面 |
| **F** | 学生端答题、待确认恢复、个人选项视图 | **端到端阻塞**（同上） | 同上 | F 交付 API-25/29/30 |
| **H** | 压测驱动、节点故障演练、P99 指标 | **验收阻塞**：指标结论必须由 H 出 | 我先保证"提交=事务提交后才成功"，把 T02/T03/T04/T07 的单元/集成证据备好 | H 跑压测与故障手册 |

### 4.3 依赖矩阵（一眼看清谁卡谁）

```
G(知识点 API-06) ──软──► B 题库演示数据 ──► B 轮次 ──► B 作答 ──► B 统计
                                            │           │          │
E(教师端页面) ◄────────── 强（我的15个接口） ─┘           │          │
F(学生端页面) ◄───────────────────────────────────────────┘          │
                                                                     │
B → C：RoundStatisticsProvider 实现 + 5 类事件 payload 对齐 ──► 教师 stats.updated 推送
B → A：ROUND_OPENED 同事务落库 + RoundViews 投影口径 ────────► API-22 快照正确
B → G：AnswerFacts 作答事实读取 ────────────────────────────► API-44 诊断 / API-45 比较
B → H：事务提交语义 + T03 证据 ─────────────────────────────► 压测与故障报告
```

### 4.4 判定口径（怎么算"可以自主"）

一条工作算自主，必须同时满足三条：
1. 用到的表都在 `V001__baseline.sql` 里；
2. 用到的公共组件已在 `edu.classroom.shared`/`classroom`/`realtime` 中存在且我只需调用；
3. 验收证据可以由我一个人在本机产生（单元测试或 MySQL 集成测试）。

不满足第 3 条的（页面、压测、诊断消费方）一律归入"依赖"，但不等于"必须先等"——它们排在自主项之后。

---

## 五 怎么完成：关键设计决策

### 5.1 所有写接口套同一个事务模板

```
@Transactional(isolation = READ_COMMITTED)
1. 初查权限（RoomAccess.requireTeacher / requireMember）
2. writer.lock(roomId)            → 拿到 classroom_writer 行锁 + 数据库时间 now
3. 重查权限                        → 锁后权限可能已变
4. [幂等] idempotency.execute(...) → 幂等记录与业务同事务
5. 业务判定（版本 / 状态 / 资格 / 截止）用 now，不用 Instant.now()
6. 写业务表
7. events.append(roomId, TYPE, payload)  → 分配 roomSeq，写 room_event + outbox
8. 返回业务视图
```

顺序不能调：**幂等查找在状态转换之前，截止判定在取得锁之后，事件必须在业务事务内追加**。这是计划书 5.1/5.2 与 A 交接说明第 32 行的共同要求。

### 5.2 截止竞争（T03 的核心）

- `deadlineAt = openedAt + durationSeconds`，开题时算定，之后不改；`open` 响应同时给 `openedAt/deadlineAt`（`serverTime` 由信封给）。
- 受理判定：`now.isBefore(deadlineAt)` **严格小于**；等于即截止。
- 客户端时间只用于观测，绝不参与判定。
- 自动截止：一个 `@Scheduled` 任务按 `deadline_at <= now` 扫描 OPEN 轮次，逐课堂 `writer.lock()` 后重查再转 CLOSED；**人工 `close` 与自动任务必须走同一个服务方法**，靠锁 + 状态检查天然幂等，两个实例并发触发只有一次成功（第二个看到非 OPEN 就返回/跳过）。
- 即使用户在截止后、自动任务尚未运行时提交，也必须由 `now >= deadlineAt` 直接拒绝 `ROUND_CLOSED`。

### 5.3 唯一作答与幂等（T02 的核心）

判定顺序（接口文档 2.4 明确要求）：
```
1. 幂等命中（同键同内容）        → 200 + 原 data + X-Idempotent-Replay: true
2. 同键不同内容                  → 409 IDEMPOTENCY_CONFLICT
3. 查 (room,round,user) 已有答案 → 选项相同：200 + 原回执（哪怕已截止）
                                   选项不同：409 ANSWER_ALREADY_SUBMITTED
4. 无已有答案 → 再判截止/资格    → ROUND_CLOSED / NOT_ELIGIBLE
5. 全部通过 → 插入 answer（依赖 uq_answer_once 兜底并发）
```
**"先查已有答案、再判截止"是容易写反的地方**：写反了，一次丢响应的重试会被判成 `ROUND_CLOSED`，学生的答案就"消失在成功与否之间"。

### 5.4 稳定选项乱序

- 开题事务内为每名冻结学生算 `option_order`：按 `HMAC-SHA256(secret, userId|roundId|optionId)` 的十六进制排序，写 `round_eligibility(round_id,user_id,option_order)`。
- 同一学生同一轮永远同一顺序；重进课堂、换实例、回放都一致。
- `shuffleOptions=false` 时仍写 `option_order`（原顺序），让读取路径只有一条分支。
- 密钥放 `application.yml` 的 `app.rounds.option-seed`（环境变量注入），不入库、不进日志。
- 学生提交的 `selectedOptionIds` 是 `optionId`，A/B 标号不参与判分。

### 5.5 题目不可变版本

- `question.latest_version` 是唯一可变的题头字段；`question_version(question_id,version)` 只插不改。
- 修订：`expectedVersion == latest_version` 才插 `version+1` 并推进 `latest_version`（同一事务，`UPDATE ... WHERE latest_version=?` 做乐观锁），否则 `VERSION_CONFLICT`。
- 轮次外键 `(question_id, question_version)` 已在基线中，历史轮次天然锁死版本。
- 归档只改 `question.archived`；`GET /questions` 默认 `archived=false`，已归档题目不可新建轮次（API-23 校验）。

### 5.6 统计与缓存重建（T05/T07 的核心）

- **唯一口径**：`submittedCount = COUNT(DISTINCT user)`（唯一键保证就是行数）、`correctCount = COUNT(is_correct)`、`unanswered = eligible_count - submitted`、`participationRate = submitted/eligible`、`correctRate = correct/submitted`；分母为 0 时返回 `null`，**不要返回 0**。
- `optionCounts` 是对 `answer.selected_option_ids` 展开后按选项计人，多选各选项次数之和可大于提交人数（界面要区分"人数/选项次数"）。
- 缓存键 `classroom:stats:<roundId>`，值含 `throughSeq + generatedAt + 全量计数`；请求带 `minSeq` 时若 `cached.throughSeq < minSeq` 就回库重算并覆盖。
- **完整替换，不做增量累加**：重复消息、重复通知都只是重算同一份快照（计划书 5.4）。
- Redis 不可用：直接回库，`freshness` 返回 `LIVE`；缓存命中返回 `CACHED`（接口有该枚举字段，别漏）。
- 实现 `RoundStatisticsProvider`：`statistics(roomId, teacher, throughSeq)` 返回同一结构的 JSON，C 的 100ms 合并窗口会自动推 `stats.updated`。

### 5.7 与 A 快照的一致性

- `ROUND_OPENED` 必须与轮次写入、冻结名单**同一事务**提交；A 的 `RoundViews.latestPublished` 是按 `room_seq` 找最后一条 `ROUND_OPENED` 再回表读轮次，事件先于/后于行写入都会读到错状态。
- 我读库的字段名要和 `RoundViews` 现有 SQL 完全对齐（`payload.round.roundId`、`option_order`、`eligible_count`、`knowledge_point_id`）。
- 学生快照里 `solution` 只在 `REVEALED` 后可见——`RoundViews` 已实现，我只需保证 `revealed` 状态是真实落库的。

### 5.8 序号与类型

- `roomSeq/throughSeq/minSeq` 一律十进制字符串传输，前端用 BigInt；我返回时用 `Long.toString`，不要 `int`。
- 时间全部 UTC `Instant`，`TIMESTAMP(3)`，JSON 里是 ISO 8601 带 `Z`。
- 未知字段：Spring 已配 `fail-on-unknown-properties: true`，我的请求 DTO 会自动 400，不用额外处理。

---

## 六 实施路线（7 个阶段，合计 12.4 人日）

| 阶段 | 内容 | 产出 | 放行条件（Gate） |
|---|---|---|---|
| **P0 准备**（0.8d） | 建分支 `b/question-answer`；跑通 `mvnw verify` 基线；确认 `V2xx` 编号；写夹具（教师+知识点+题目） | 分支、夹具、基线测试记录 | 基线测试全绿；夹具能造出"可开题"的最小数据 |
| **P1 题库**（2.0d） | API-07～11 | `question` 包四层 + `QuestionIT` | 版本不可变、`OPTION_INVALID`、`VERSION_CONFLICT` 用例通过 |
| **P2 轮次**（3.3d） | API-23/24/25/26/27/28 + 4 类轮次事件 | `answer` 包的 `RoundService`/`RoundViews` 扩展 | 开题冻结、`ROUND_ALREADY_OPEN`、结课后仍可 `reveal`、`ROUND_OPENED` 能被 `RoomSnapshotIT` 读到 |
| **P3 作答**（1.9d） | API-29/30 + 自动截止任务 + 限流 | `AnswerService`、`RoundAutoCloser` | T02/T03/T04 集成用例通过；截止后重试返原回执 |
| **P4 统计**（2.0d） | API-31/32 + Redis 缓存 + `RoundStatisticsProvider` | `StatisticsService`、`StatisticsCache`、SPI 适配 | T05/T07；`minSeq` 覆盖判定；清空 Redis 后计数一致 |
| **P5 联调**（1.7d） | 接 C 的 `stats.updated`、A 的快照、G 的事实读取；E/F 页面联调 | 联调记录、`AnswerFacts` | 教师端能看到推送统计；G 能算出诊断分子分母 |
| **P6 验收**（0.7d） | 更新 `api-status.json` + 交接表 + 写 `b-member-handoff.md` + 测试报告 | 交付文档与证据 | `node tools/check-contract.mjs` 通过；`-Pintegration verify` 全绿 |

> 关键排序理由：题库 → 轮次 → 作答 → 统计是**数据依赖顺序**；统计必须在作答之后，因为缓存覆盖序号来自 `ANSWER_ACCEPTED` 的 `roomSeq`。反向做会返工。

---

## 七 任务卡（24 项，与 `b-member-task-board.csv` 一一对应）

| 编号 | 任务 | 类型 | 依赖 | 主要验收证据 |
|---|---|---|---|---|
| B-01 | 建分支、跑基线、确认迁移编号与夹具 | 自主 | — | 基线测试记录 |
| B-02 | 题库 domain/persistence（Question、QuestionVersion 仓储） | 自主 | B-01 | 仓储单测 |
| B-03 | API-08 创建题目（含选项/题型校验） | 自主 | B-02 | `QuestionIT.create` |
| B-04 | API-09/10 读取与修订（版本+1、不可变） | 自主 | B-02 | `QuestionIT.revise` |
| B-05 | API-07 题库分页（游标、过滤） | 自主 | B-02 | `QuestionIT.page` |
| B-06 | API-11 归档 | 自主 | B-02 | `QuestionIT.archive` |
| B-07 | 轮次 state machine 与仓储 | 自主 | B-02 | `RoundIT` |
| B-08 | API-23 建轮次（含二次测验校验） | 自主 | B-07 | `RoundIT.create`、`RETEST_INVALID` |
| B-09 | 选项稳定乱序（HMAC + 冻结） | 自主 | B-07 | `OptionOrderTest`（纯单测） |
| B-10 | API-26 开题（冻结名单/截止/事件） | 自主 | B-08/B-09 | `RoundOpenIT`、快照可读到新轮次 |
| B-11 | API-27/28 截止与公布 | 自主 | B-10 | `RoundIT.closeReveal` |
| B-12 | API-24/25 列表与个人视图（学生裁剪） | 自主 | B-10 | 学生看不到 DRAFT/solution |
| B-13 | 判分规则（单选/多选/判断） | 自主 | — | `GradingTest` |
| B-14 | API-29 提交答案（幂等+唯一+截止） | 自主 | B-10/B-13 | `RepeatSubmitIT`、`DeadlineRaceIT` |
| B-15 | 自动截止任务（双实例安全） | 自主 | B-11 | `AutoCloseIT`（两线程并发只转一次） |
| B-16 | API-30 我的作答 | 自主 | B-14 | 无记录返 `null`；公布前 `isCorrect=null` |
| B-17 | API-31 统计 + Redis 缓存 + 重建 | 自主 | B-14 | `StatisticsIT`、`StatisticsCacheTest` |
| B-18 | `AnswerFacts` 只读事实查询（交付给 G） | 自主（反向交付） | B-14 | G 接入说明 + 单测 |
| B-19 | 实现 `RoundStatisticsProvider`（接入 C 推送） | 依赖 C 已交付 | B-17 | 教师端收到 `stats.updated` |
| B-20 | API-32 作答明细分页 | 自主 | B-14 | `AnswerPageIT` |
| B-21 | 迁移 V201+（如有索引需要） | 自主 | B-01 | 空库重建迁移通过 |
| B-22 | E/F 页面联调 | 依赖 E、F | B-12/B-14/B-16 | 联调记录（截图/脚本输出） |
| B-23 | G 诊断/比较联调 | 依赖 G | B-18 | 分子分母可核对 |
| B-24 | 更新状态、交接文档、测试报告 | 自主 | 全部 | `check-contract.mjs` 通过 |

**自主 21 项 / 依赖 3 项**（B-19 依赖 C，但 C 已交付、只差我按签名实现；B-22 依赖 E/F 页面；B-23 依赖 G 的诊断与比较）。合计 **24 项、约 12.4 人日**，其中自主部分 **10.2 人日**。

> 口径说明：B-08 与 B-18 在"演示数据 / 消费方"上分别与 G 有软依赖，但编码与自测不受阻，因此计入自主。

---

## 八 测试与验收

### 8.1 我要覆盖的用例（对齐计划书 10.3）

| 用例 | 我的验证点 | 测试类 |
|---|---|---|
| T02 重复提交 | 同键同内容、不同键同内容、同键不同内容、不同键改答 | `RepeatSubmitIT` |
| T03 截止竞争 | 截止前后并发提交 + 同时人工截止；以锁后 DB 时间判定 | `DeadlineRaceIT` |
| T04 提交后宕机 | 答案持久化与推送解耦（事件+Outbox 同事务） | `AnswerIT.outboxSameTx` |
| T05 消息重复 | 统计不重复累加 | `StatisticsCacheTest` |
| T07 缓存重建 | 清空 Redis 后计数一致 | `StatisticsIT.rebuild` |
| T09 快照竞态 | 开题与读快照并发无缺失 | 与 A 共用 `RoomSnapshotIT` |
| T11 诊断边界（数据面） | 0/4/5 份样本、59/60/79/80% 正确率下我的计数正确 | `StatisticsIT.boundaries` |
| T13 身份隔离 | 学生请求他人明细、教师请求他人题目被拒 | `QuestionIT.isolation` |

### 8.2 命令

```powershell
node tools/check-contract.mjs                 # 契约与交接表
cd backend; .\mvnw.cmd -B -ntp verify         # 单元 + 打包
.\mvnw.cmd -B -ntp -Pintegration verify       # 真实 MySQL
node tools/sync-contract-index.mjs            # 改状态后必须执行
```

---

## 九 风险与坑（开工前先记住）

1. **幂等与截止的顺序**：先判截止再查已有答案 → 丢响应重试被判 `ROUND_CLOSED`，答案"假失败"。必须按 5.3 的顺序写。
2. **自动截止双实例并发**：两个实例同时扫到同一轮次，必须靠 `writer.lock()` + 锁后重查状态，不能只靠 `UPDATE ... WHERE state='OPEN'` 影响行数判断（行数判断本身可以，但仍需在锁内取 `now` 并追加事件）。
3. **`ROUND_OPENED` 与轮次行不同事务**：A 的快照会读到"有事件、无轮次"或"有轮次、无事件"，触发 `IllegalStateException`。
4. **统计返回 0 而不是 null**：分母为 0 时契约要求 `null`，前端据此显示"尚无样本"；返回 0 会让演示面板显示假的 0% 正确率。
5. **`optionId` 缺失或重复**：C 的 `reorderOptions` 会抛异常并中断整批推送；题库校验必须保证 `SID`/`MULTIPLE` 的 `optionId` 在全卷唯一。
6. **迁移乱序**：`out-of-order=true` 已开，但我的迁移不能依赖别人尚未提交的迁移；索引迁移写成幂等（`CREATE INDEX` 前判断存在性）更稳。
7. **JSON 规范化**：`selectedOptionIds` 是集合语义，幂等哈希前必须去重+排序；否则同一逻辑答案换个顺序会被判 `IDEMPOTENCY_CONFLICT`。
8. **序号用 Number 比较**：`roomSeq` 超过 2^53 后 JS Number 会丢精度，后端返回字符串、前端 BigInt，我这边绝不能返回 `int`。
9. **Redis 统计当成事实**：`ANSWER_ACCEPTED` 的 `roomSeq` 与缓存 `throughSeq` 不一致时，教师端会显示"还没包含这条答案"的统计；`minSeq` 就是为这个场景存在的，别省。
10. **课题结束后的 `reveal`**：A 的 `RoundClosure` 只把 OPEN→CLOSED，`ROOM_ENDED` 之后仍允许 `reveal`；我的 `reveal` 不能校验"课堂必须 RUNNING"。
11. **本机 JDK 与 enforcer 冲突**：`pom.xml` 的 enforcer 要求 JDK `[17,18)`，本机装的是 JDK 25，`mvnw verify` 会直接失败。P0 第一件事就是装 JDK 17 或按 C 的交接记录临时跳过 enforcer，否则连基线测试都跑不起来。

---

## 十 要新建/修改的文件清单

### 新建（`backend/src/main/java/edu/classroom/question/`）
```
api/QuestionController.java           API-07～11
application/QuestionService.java      写事务 + 幂等 + 版本
application/QuestionValidator.java    OPTION_INVALID 校验
application/QuestionViews.java        Question/Page 投影
domain/QuestionModels.java            Write/Option/Question/Page records
persistence/QuestionRepository.java   question + question_version
```
### 新建（`backend/src/main/java/edu/classroom/answer/`）
```
api/RoundController.java              API-23～28
api/AnswerController.java             API-29/30/32
api/StatisticsController.java         API-31
application/RoundService.java         建轮次/开题/截止/公布
application/RoundOpenService.java     冻结名单+选项顺序+deadline
application/AnswerService.java        唯一作答+幂等+截止
application/Grading.java              判分
application/OptionOrder.java          HMAC 稳定乱序
application/StatisticsService.java    统计口径 + minSeq
application/StatisticsCache.java      Redis 完整替换 + 降级
application/StatisticsProviderAdapter.java  implements RoundStatisticsProvider
application/RoundAutoCloser.java      @Scheduled 自动截止
application/AnswerFacts.java          给 G 的事实读取
domain/RoundModels.java, AnswerModels.java, StatisticsModels.java
persistence/RoundRepository.java, EligibilityRepository.java,
            AnswerRepository.java, StatisticsRepository.java
```
### 修改
- `question/RoundViews.java`：补齐开题后读取口径（如需要）
- `backend/src/main/resources/application.yml`：`app.rounds.option-seed`、`app.statistics.*`
- `backend/src/main/resources/db/migration/V2xx__*.sql`（按需）
- `docs/api-status.json` + `docs/module-handoffs.md`（`sync-contract-index.mjs` 生成）
- 新增 `docs/b-member-handoff.md`、`docs/test-reports/b-member-verification.md`

### 不动
`V001__baseline.sql`、`shared/*`、`realtime/*`、`classroom/*`、`identity/*` —— 任何需要改这些的地方，先按"跨模块变更"找联调伙伴确认。

---

## 十一 进度怎么记

1. **每次动工前**：在 `docs/b-member-progress.md` 追加一条"本轮目标"，从 `docs/b-member-task-board.csv` 挑 1～3 张卡，状态改 `进行中`。
2. **每次收工**：写"完成/未完成/证据位置/新发现阻塞"，卡片状态改 `已完成` 或保持 `进行中`，并记录命令输出路径。
3. **每个阶段收尾**：更新 `docs/api-status.json` → 跑 `node tools/sync-contract-index.mjs` → 跑 `node tools/check-contract.mjs` → 把结果写进 `docs/test-reports/b-member-verification.md`。
4. **状态词统一**：`待开始 / 进行中 / 已完成（单测）/ 已完成（MySQL）/ 已完成（联调）/ 阻塞`。**没有证据不许写"已完成"**（计划书 10.4 的要求）。
5. **阻塞必须写清**：卡在哪张卡、等谁、等什么、我用什么绕行方案顶住。

---

## 十二 基底文件对应关系（我读到的依据）

| 依据 | 章节 | 用在哪 |
|---|---|---|
| 项目计划书 | 9 八人分工表（B 行） | 职责边界、联调伙伴 A/E/F |
| 项目计划书 | 5.1～5.6 核心机制 | 答案何时算成功、并发截止、事件发布、统计缓存、倒计时、断线 |
| 项目计划书 | 6 数据模型 | 5 张表的约束语义 |
| 项目计划书 | 10.2/10.3 | 指标口径与 T02/T03/T04/T05/T07/T09/T11 用例 |
| 接口文档 | 2.4/2.5 | 幂等、版本冲突、统一业务判定 |
| 接口文档 | 4.2/4.4 | 15 个接口的请求/响应/特有错误 |
| 接口文档 | 6.1 | 5 类事件 payload 与可见范围 |
| 接口文档 | 9.8～9.11、9.20～9.27 | Question/QuestionWrite/Round/Answer/Statistics 字段约束 |
| 接口文档 | 10 错误码 | 我的 5 个特有错误码 |

> 注：工作区两份基底 docx 与 `repo/docs/spec/*.docx` **SHA256 完全一致**，即基底文件就是仓库当前契约版本（1.0），不存在版本漂移。



