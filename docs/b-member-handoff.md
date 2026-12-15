# B 成员交接说明

B 负责题库、轮次、作答与统计，交付 **API-07～11、API-23～32 共 15 项 HTTP 接口**、**5 类持久化事件**（`ROUND_CREATED`、`ROUND_OPENED`、`ROUND_CLOSED`、`ROUND_REVEALED`、`ANSWER_ACCEPTED`）、**1 条迁移**（V201）和 **1 个给 G 的只读事实入口**。接口路径、请求字段和响应模型沿用 `docs/spec/openapi.json`，未改动契约。

## 已完成的功能

| 接口 | 行为 |
|---|---|
| API-07～11 | 题库分页（按知识点/归档过滤、稳定游标）、创建题目、按版本读取、修订生成 `version+1`、归档；题目内容存 `question_version` 不可变，历史轮次继续引用原版本 |
| API-23～25 | 建轮次（题目归属/未归档/二次测验三项校验）、轮次分页、个人轮次视图（学生看不到 DRAFT，未公布前 `solution=null`，选项按个人冻结顺序） |
| API-26 | 发布题目：同一事务冻结 JOINED 名单、题目版本、`deadlineAt` 与每名学生的选项顺序，并追加 `ROUND_OPENED` |
| API-27/28 | 提前截止与公布；结课之后仍允许公布已截止题目 |
| API-29 | 提交正式答案：先查已有答案、再判截止与资格，事务提交后才返回 201；答案 `room_seq` 与 `ANSWER_ACCEPTED` 的 `roomSeq` 严格一致 |
| API-30 | 本人作答：无记录返回 `answer:null`（200，不返回 404）；公布前 `isCorrect=null` |
| API-31 | 教师统计：唯一答案计数、正确率/参与率、选项次数；`minSeq` 覆盖判定，缓存不足回库重算 |
| API-32 | 教师作答明细：按 `acceptedAt, answerId` 稳定分页 |

| 模块/入口 | 实现内容 |
|---|---|
| `question/QuestionRules` | 题型与选项集合校验：`optionId` 唯一、正确集合属于选项、判断题固定 `true`/`false`、单选与判断恰好一项；失败统一 `OPTION_INVALID` |
| `answer/OptionOrder` | HMAC-SHA256(seed, userId\|roundId\|optionId) 排序；开题时冻结进 `round_eligibility.option_order`，读取只认冻结值 |
| `answer/RoundService.autoClose` | 到期自动截止：逐课堂取写锁后重查再转 CLOSED，与人工 `close` 共用状态判断，两个实例并发只有一次转换 |
| `answer/StatisticsService` | 统计口径与 `freshness`（LIVE/CACHED）；分母为 0 返回 `null`，不返回 0 |
| `answer/RedisStatisticsStore` | `classroom:stats:<roundId>` 全量快照 + TTL；Redis 故障时读写都退化为"未命中"，不影响作答 |
| `answer/RoundStatisticsProviderAdapter` | 实现 C 的 `RoundStatisticsProvider`，教师端因此自动收到 100ms 合并窗口的 `stats.updated` |
| `answer/AnswerFacts` | 给 G 的只读事实：按轮次的作答事实、已公布轮次、冻结名单、计数与轮次状态 |
| `V201__question_round_lookup_indexes.sql` | 题库列表与自动截止巡检需要的两个索引；只依赖 V001，可乱序执行 |

## 与各成员的接入点

| 对接成员 | 我使用的入口 | 我提供的入口/约定 |
|---|---|---|
| A | `RoomAccess`、`RoomRepository`、`ClassroomWriter.lock`、`IdempotencyExecutor`、`EventAppender`、`RoomModels` | `RoundViews.latestPublished` 依赖我在**同一事务**写入的 `ROUND_OPENED`；`RoundClosure` 的 `CLOSED`/`version+1` 语义与我的 `close` 完全一致 |
| C | `RateLimitService.acquire(ANSWER_SUBMIT)`、`RoundStatisticsProvider` SPI、`EventVisibilityProjector` 的字段口径 | 5 类事件 payload 与投影逐字段对齐：`ROUND_OPENED.round.options[].optionId` 必须齐全（C 会按 `option_order` 重排）、学生视图 `solution` 由我置空、`ANSWER_ACCEPTED.answer.isCorrect` 我给教师真值 |
| D | 无直接数据依赖 | 举手要求课堂 RUNNING，我的 `open` 用同一状态判断；`ROUND_CLOSED` 只改状态，不影响通话名额 |
| E | API-07/23/24/25/26/27/28/31/32 | 教师端可据此实现题库编辑、发题、统计图与明细；统计推送已通 |
| F | API-25/29/30 | 学生端做题：`/answers/me` 是"丢失响应后先查询再重试"的入口；`answer:null` 表示未提交 |
| G | 无（我不依赖 G 的接口） | `AnswerFacts` + `revealedRoundIds` + `frozenStudentIds` + `tally`，诊断与二次测验可直接使用；知识点行仍由 G 的 API-06 负责创建 |
| H | 无 | 事务提交语义与 `ANSWER_SUBMITTED` 观测面：答案成功必有回执、事件与 Outbox 同事务；T02/T03/T04/T05/T07 的集成用例、200 人规模用例与真实 Redis 用例可直接用于故障与压测脚本 |

## 需要特别说明的语义

1. **截止判定的时间来源**：`open` 用 `ClassroomWriter.lock` 返回的**数据库时间**写 `deadlineAt`；`submit` 用同一把锁返回的 `now` 与 `deadlineAt` 比较，要求严格小于。客户端时间不参与判定。
2. **幂等与已有答案的顺序**：同键重放 → 原回执；不同键同选项 → 200 + 原回执；不同键不同选项 → `ANSWER_ALREADY_SUBMITTED`；无已有答案才判截止与资格。这个顺序保证"丢响应后重试"永远返回原回执，即使已经截止。
3. **序号一致性**：`submit` 在持有课堂写锁时读 `classroom_writer.last_seq` 预估序号，插入答案后用 `EventAppender.append` 追加事件；锁保证两者相同，代码里有断言，不一致直接回滚。
4. **选项顺序**：`shuffleOptions=false` 也写 `option_order`（原顺序），读取路径只有一条分支；`app.rounds.option-seed` 必须两个实例一致，生产环境用 `ROUND_OPTION_SEED` 注入。
5. **统计分母**：`eligibleCount` 是开题冻结人数，`submittedCount` 是唯一答案行数；`correctRate` 在 `submittedCount=0` 时为 `null`，`participationRate` 在 `eligibleCount=0` 时为 `null`。
6. **新增配置**：`app.rounds.*`（option-seed、auto-close-enabled/ms/batch、statistics-cache-enabled/ms）；测试 profile 关闭自动巡检与缓存，保证用例确定性。

## 尚未完成 / 已知限制

- **真实 Redis 已在本机验证**：用 `redis:7.4` 容器跑通 `RedisStatisticsStoreIT`（键前缀 `classroom:stats:`、TTL、覆盖写、Redis 不可用降级）。该用例由 `CLASSROOM_TEST_REDIS_HOST/PORT/PASSWORD` 开关，未配置时自动跳过，H 可在 Compose 环境按同一变量复现。
- **E/F 页面联调未进行**：教师端与学生端页面尚未交付，我的接口只用 HTTP 断言验证。
- **G 的诊断/比较未联调**：`AnswerFacts` 已就绪，但 API-44/45 由 G 实现，尚未对接。
- **跨节点（两进程）与压测未做**：`autoClose` 的并发串行化用同一 JVM 的两个线程验证（`RoundScaleIT`），两个真实应用进程的版本与 P99 由 H 验收；200 人规模的功能正确性已由 `RoundScaleIT` 覆盖（200 条作答、序号唯一、统计 200/200）。
- **MySQL 版本差异**：本机用 MySQL 8.4.9 验证；CI 使用固定摘要的 8.0 镜像，`FOR UPDATE OF r` 等语法两者都支持，最终以 CI 结果为准。

## 与 main 合并后的接入（2026-12-15）

- B 的实现已 rebase 到 `main` @ `2113323`，与 F/G/H/D/C 的交付在同一基线上。
- 作答序号改用 A 的 `EventAppender.appendSequenced(roomId, type, seq -> payload)`：事件载荷与答案行由同一个 `seq` 生成，不再需要锁内预估。
- 新增 `tools/smoke-answers.mjs`：用预置账号跑完整答题链路与真实二测，样例写入 `artifacts/sample-classroom.json`，可直接交给 E/F/G 复现。

## 本地验证

见 [B 模块验证记录](test-reports/b-member-verification.md)。命令为 `backend/mvnw -Pintegration verify`；本机用独立 MySQL 库 `classroom_it` 代替容器，配置方式同 [运行与验收](testing.md)。


