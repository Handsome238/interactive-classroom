# B 题库、轮次与作答交接与验收报告

**2026-12-17 · main 基线 fa3fb6d · B 交接版（已合入 main 74fe718，208 单元 / 113 集成通过）**

**结论：B 负责的 15 个接口、5 类事件、迁移与统计缓存已完成，真实 MySQL 集成验证通过（208 项单元、113 项集成，其中 B 新增 15 + 46）。E 报告里"题库/轮次接口 404"在 B 分支上已解除。联调样例 1 和 2 已用真实课堂跑通：5 人全答 3 人答对（参与率 100%、正确率 60%），第 6 人开题后加入只能看题不能作答；二次测验配对 5 人，60% → 80%，提高 20 个百分点，诊断 11 份样本、8 份正确。剩余工作只有 E/F 的浏览器级联调，以及 H 的 Compose 对账（C1/C3/C4/C7）与压测。**

依据为 [项目计划书](spec/project-plan.docx)、[接口报告](spec/interface-spec.docx)、[OpenAPI](spec/openapi.json)、[接口交付清单](module-handoffs.md) 和 [团队验收清单](reviews/2026-12-14-team-priorities.md)。本报告只更新 B 的实现与验证，不修改其他成员的结论。

## 1. 从哪里接手

B 的代码在 `backend/src/main/java/edu/classroom/question`（题库）与 `edu/classroom/answer`（轮次、作答、统计），迁移为 `V201__question_round_lookup_indexes.sql`。

| 场景 | 操作与代码入口 | 关键行为 |
|---|---|---|
| 题库与版本 | [QuestionService](../backend/src/main/java/edu/classroom/question/QuestionService.java) · [QuestionController](../backend/src/main/java/edu/classroom/question/QuestionController.java) | 题目内容存 `question_version` 不可变；修订生成 `version+1`，旧版本保留；归档只标记不删除；列表默认只返回未归档题目，按知识点过滤。 |
| 建轮次与发题 | [RoundService](../backend/src/main/java/edu/classroom/answer/RoundService.java) · [OptionOrder](../backend/src/main/java/edu/classroom/answer/OptionOrder.java) | 建轮次时绑定题目版本；开题在**同一事务**冻结 JOINED 名单、题目版本、`deadlineAt` 和每名学生的选项顺序（HMAC 稳定乱序），并追加 `ROUND_OPENED`。课堂必须 RUNNING，且同一课堂最多一个 OPEN。 |
| 作答与回执 | [AnswerService](../backend/src/main/java/edu/classroom/answer/AnswerService.java) · [Grading](../backend/src/main/java/edu/classroom/answer/Grading.java) | 先查已有答案、再判截止与资格。同键重放返回原回执；不同键相同选项返回原回执；改答返回 `ANSWER_ALREADY_SUBMITTED`。答案与 `ANSWER_ACCEPTED` 共用 A 的 `EventAppender.appendSequenced` 序号，`room_seq` 与事件序号必然一致。 |
| 统计与缓存 | [StatisticsService](../backend/src/main/java/edu/classroom/answer/StatisticsService.java) · [RedisStatisticsStore](../backend/src/main/java/edu/classroom/answer/RedisStatisticsStore.java) · [RoundStatisticsProviderAdapter](../backend/src/main/java/edu/classroom/answer/RoundStatisticsProviderAdapter.java) | 口径：唯一答案行数、正确率=正确/已提交、参与率=已提交/冻结人数；分母为 0 返回 `null`。缓存带 `throughSeq`，`minSeq` 覆盖不足回库重算；Redis 不可用退化为未命中。实现 C 的 SPI，教师端自动收到 `stats.updated`。 |
| 截止、公布与自动截止 | [RoundAutoCloser](../backend/src/main/java/edu/classroom/answer/RoundAutoCloser.java) | 人工 close 与自动巡检共用写锁与状态判断；结课由 A 的 `RoundClosure` 关闭 OPEN 轮次，结课后仍允许公布。 |
| 给 G 的事实入口 | [AnswerFacts](../backend/src/main/java/edu/classroom/answer/AnswerFacts.java) | 只读：按轮次的作答事实、已公布轮次、冻结名单、计数与轮次状态。诊断与二测比较直接使用。 |

## 2. 接口对照与验收边界

HTTP 前缀 `/api/v1`。B 的 15 项在 [api-status.json](api-status.json) 中已为"已实现（MySQL验证）"，与 [接口交付清单](module-handoffs.md) 一致。

| 计划书 | 接口与协作方 | 本轮结果 |
|---|---|---|
| FR03 | G · API-05/06，B · API-07～11 | 知识点由 G 的接口创建，B 的建题、按版本读取、修订、归档、列表实测通过；真实课堂用 G 的知识点走通。 |
| FR04～06 | B · API-23～32，C/F · 统计推送和学生作答 | 建轮次、开题冻结、个人视图、提交、截止、公布、统计、明细、本人作答全部实测；5 人参与率 100%、正确率 60%。 |
| FR09 | A/C/F/G · API-22、41～43，B · 答案与事件同事务 | 答案、事件与 Outbox 同事务；开题事件与轮次行同事务，A 的快照能读到当前轮次。跨节点恢复由 C/H 的工具验证。 |
| FR11～12 | G · API-44/45，B · 题目、轮次与作答事实 | 二测换同知识点新题：6 人作答、配对 5 人、60%→80%（+20 个百分点）；诊断 11 份样本、8 份正确、状态 `CONSOLIDATE`。规则本身由 G 实现。 |
| FR13～14 | H · API-46/47、部署与压测 | 200 人功能面已测（200 条作答、序号唯一、统计 200/200）；P99 与 Compose 对账待 H。 |

## 3. 测试证据

| 检查 | 本次执行结果 | 覆盖范围 |
|---|---|---|
| `mvn -Pintegration verify`（空库重建后一次运行） | **BUILD SUCCESS**：单元 **208** 项、集成 **113** 项，失败/错误/跳过均为 0 | 后端全项目；B 新增单元 15 项、集成 46 项（含 A/C/D/F/G/H 用例） |
| 真实 MySQL 8.4.9 + Redis 7.4 | 通过 | 迁移 V001→V201、`RedisStatisticsStoreIT` 5 项（键前缀、TTL、覆盖写、降级） |
| `node tools/check-contract.mjs` | `PASS: 47 HTTP 接口，引用、写入约定、负责人和交接表一致` | 契约、引用、负责人、交接表 |
| `node tools/smoke-answers.mjs` | 全部通过（46 项断言） | 知识点(G)→建题→课堂/加入→开题→5 人作答→统计→第 6 人越权→截止/公布→二测→诊断 |
| `node tools/reconcile.mjs --no-db` | C2、C5、C6 通过；C1/C3/C4/C7 因本地未用 compose 的 mysql 容器而 SKIP | 26 条事件、扫描到上界、学生视角 10/26、回放 `headSeq` = 快照 `throughSeq` |
| C7 同口径人工核对（API 回执 vs 数据库答案） | 11 = 11，缺失 0、多余 0 | 两个轮次、全部学生 |

### 真实课堂对账

样例课堂 `321e0cc4-8386-4dc1-ba06-ed32e0df8f80`，加入码 `479742`（脚本自动创建，可重跑生成新课堂）。

| 项 | 实测 |
|---|---|
| 第一轮（5 人） | 提交 5、正确 3、正确率 0.6、参与率 1.0、选项次数和 5；`throughSeq` 13 覆盖最后一条答案（roomSeq 9～13） |
| 第 6 人开题后加入 | 能读取本轮的题目（`eligible=false`），提交返回 403 `NOT_ELIGIBLE` |
| 公布前后 | 公布前 `solution=null`、回执 `isCorrect=null`；公布后学生读到标准答案与本人判分 |
| 第二轮二测（6 人） | 冻结 6 人；全班 5/6 正确；配对 5 人，`beforeRate=0.6`、`afterRate=0.8`、`changePercentagePoints=20` |
| 诊断（API-44） | `roundCount=2`、`responseCount=11`、`correctCount=8`、`correctRate=0.7273`、`status=CONSOLIDATE` |
| 样例标识 | `artifacts/sample-classroom.json`（roomId、joinCode、两轮 roundId、学生账号与期望指标） |

### 异常及处理

- **E 报告中的 404**：该 404 出现在 B 合入前的 main；B 合入后（main 74fe718）47 项接口全部有入口。请求路由为 `/api/v1/questions`、`/api/v1/rooms/{roomId}/rounds`。
- **幂等与截止的顺序**：先查已有答案再判截止；若写反，丢响应后的重试会被判 `ROUND_CLOSED`，答案落在成功与失败之间。已有回归用例覆盖。
- **序号一致性**：起初在锁内预估序号再断言；main 上 A 新增 `appendSequenced` 后改为同一个序号函数生成答案与事件，旧做法与断言已删除。
- **本地环境**：Docker Hub 不可达，MySQL 用本机 8.4.9 独立端口 3307（`CLASSROOM_TEST_DB_URL`），Redis 用镜像站 `redis:7.4`（端口 16379）；均不指向业务库。
- **G 的新改动**：main 快照（fa3fb6d）比本地基线新，已合入 G 的诊断配置与回放播放器相关文件，并重跑全套验证。

## 4. 如何复跑

后端需 JDK 17（`pom.xml` 的 enforcer 要求 `[17,18)`）、Maven 3.9+；前端与浏览器验收按 E 报告的步骤。

```powershell
# 1. 准备独立测试库（不要指向业务库）
$env:CLASSROOM_TEST_DB_URL = 'jdbc:mysql://127.0.0.1:3307/classroom_it?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:CLASSROOM_TEST_DB_USER = 'classroom'
$env:CLASSROOM_TEST_DB_PASSWORD = '<测试库密码>'

# 2. 可选：有 Redis 时启用真实缓存用例，未设置自动跳过
$env:CLASSROOM_TEST_REDIS_HOST = '127.0.0.1'
$env:CLASSROOM_TEST_REDIS_PORT = '16379'
$env:CLASSROOM_TEST_REDIS_PASSWORD = '<测试 Redis 密码>'

# 3. 全套验证
cd backend
.\mvnw.cmd -B -ntp -Pintegration verify
cd ..
node tools/check-contract.mjs

# 4. 启动一个带预置账号的后端（示例：本机 18080），再跑样例课堂
#    需要 SEED_ENABLED=true、SEED_STUDENT_COUNT>=6，密码取 .env
node tools/smoke-answers.mjs --base http://127.0.0.1:18080
node tools/reconcile.mjs --base http://127.0.0.1:18080 --room <上一步输出的 roomId> --no-db
```

`smoke-answers.mjs` 会创建课堂、知识点、两轮题目并作答，是**演示数据**；证据写入 `artifacts/`，已被 gitignore。

## 5. 解除阻塞后的签收条件

| 顺序 | 负责人及操作 | 通过标准 |
|---|---|---|
| 1 | **E、F 用已合入 main 的 15 项接口联调真实课堂**（浏览器） | 与样例 1 一致：5 人开题后第 6 人加入只能看题；5 人全答 3 人答对；教师无需刷新看到参与率 100%、正确率 60%；公布前学生看不到标准答案。 |
| 2 | **E、F、G 同课堂完成诊断、二测与回放** | 与样例 2 一致：配对 5 人 60%→80%（+20 个百分点）；公布前后按序号核对历史状态。 |
| 3 | **H 在 Compose 双实例下跑 `reconcile.mjs`（含 DB：C1/C3/C4/C7）与 `load-driver.mjs --scenario answers`、100 轮对账** | 回执与数据库逐条一致；200 人集中作答 P99 < 1 秒；故障样本分开记录。 |

前两项的数据面已由 `smoke-answers.mjs` 在真实 MySQL 上验证；待补的是浏览器与 Compose 环境下的记录。
