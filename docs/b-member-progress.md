# B 成员进度记录

> 用途：逐轮记录"做了什么 / 证据在哪 / 卡在哪"，作为交付时的过程证据。
> 规则：没有证据不写"已完成"；阻塞必须写清"等谁、等什么、我的绕行方案"。
> 任务卡明细见 [b-member-task-board.csv](b-member-task-board.csv)，整体方案见 [b-member-plan.md](b-member-plan.md)。

---

## 一 当前快照

| 项目 | 值 |
|---|---|
| 记录日期 | 2026-12-11 |
| 代码基线 | `main` @ `fa3fb6d`（含 F/G/H/D/C 交付与 G 诊断配置化）+ B 的实现，分支 `b/question-answer` |
| 契约版本 | 接口文档 1.0 / 项目计划书 1.0（未改契约） |
| 我的接口完成度 | **15 / 15**（API-07～11、API-23～32） |
| 我的任务完成度 | **22 / 24**（余下 B-22、B-23 依赖 E/F 与 G） |
| 本轮测试 | 合并 main 后：单元 208 项 + 集成 113 项（B 新增 46 项），真实 MySQL 8.4.9 与 Redis 7.4 |
| 当前阶段 | P6 验收完成；E/F 页面与 G 诊断联调待对方交付 |

### 阶段进度

| 阶段 | 任务卡 | 完成/总数 | 状态 | 说明 |
|---|---|---|---|---|
| P0 准备 | B-01、B-21 | 2/2 | 已完成 | JDK 17 + Maven 3.9.9 构建通过；V201 迁移在空库上执行成功 |
| P1 题库 | B-02～B-06 | 5/5 | 已完成 | `QuestionIT` 3 项通过 |
| P2 轮次 | B-07～B-12、B-15 | 7/7 | 已完成 | `RoundIT` 11 项通过 |
| P3 作答 | B-13、B-14、B-16、B-20 | 4/4 | 已完成 | `AnswerIT` 7 项、`DeadlineRaceIT` 2 项通过 |
| P4 统计 | B-17、B-18、B-19 | 3/3 | 已完成 | `StatisticsIT` 7 项、`StatisticsCacheIT` 1 项、`RedisStatisticsStoreIT` 5 项（真实 Redis）通过 |
| P5 联调 | B-22、B-23 | 1/2 | 进行中 | E/F/G 已交付；已用 HTTP 冒烟跑通二测与诊断，页面级联调待 E/F |
| P6 验收 | B-24 | 1/1 | 已完成 | 契约检查通过、状态已同步 |

### 工作量核对

| 类型 | 任务数 | 人日 | 实际 |
|---|---|---|---|
| 自主 | 21 | 10.2 | 21 项完成 |
| 依赖 | 3 | 2.2 | B-19 完成；B-22、B-23 阻塞 |

---

## 二 阻塞清单（当前）

| # | 阻塞项 | 卡住我的哪张卡 | 等谁 | 等什么 | 我的绕行方案 | 影响等级 |
|---|---|---|---|---|---|---|
| 1 | 知识点正式接口 | 演示数据 | G | API-05/06 | 已用真实表夹具建立知识点（不注册替代业务接口），G 交付后改为走 HTTP | 已绕开 |
| 2 | 教师端页面 | B-22 | E | 题库编辑、发题、统计图界面 | 接口已用 HTTP 集成测试全覆盖；页面到位后只做联调 | 软（阻塞端到端演示） |
| 3 | 学生端页面 | B-22 | F | 答题、待确认恢复界面 | 同上 | 软（阻塞端到端演示） |
| 4 | 诊断与二次测验 | B-23 | G | API-44/45 | `AnswerFacts` 已交付并可用，等 G 接入 | 软 |
| 5 | 跨节点（两进程）演练 | 自动截止与续课 | H | Compose 中的双实例 | 同 JVM 双线程已验证锁语义（`RoundScaleIT`），两进程版本由 H 补 | 软 |
| 6 | 压测与故障演练 | 指标结论 | H | 压测驱动与故障手册 | 已备好 T02/T03/T04/T07 的集成证据 | 软 |

> 现状判断：**没有硬阻塞**。15 个接口已实现并验证，剩余两项都属于"等对方页面/接口"。

---

## 三 记录明细

### 第 0 轮 · 2026-12-11 · 只做分析，未改业务代码

**本轮目标**：读通两份基底文件与仓库现状，产出 B 的工作分析、实施计划、任务看板与进度机制。

**完成**
1. 读通项目计划书（十二章）与接口文档（47 接口、15 类事件、数据字典），锁定 B 的边界：15 个接口 + 5 类事件 + 5 张表 + 2 个跨模块契约。
2. 盘点仓库现状：确认 `question`/`answer` 两个包只有 `RoundViews.java`、`RoundClosure.java` 与两个 `package-info.java`，15 个接口全部"待实现"。
3. 核对"地基"是否够用：`ClassroomWriter`（锁 + DB 时间）、`IdempotencyExecutor`（规范化哈希 + 同事务）、`EventAppender`（`last_seq+1` + `room_event` + `outbox`）、`RoomAccess`、`RoundClosure`、`RoundViews`、`RoundStatisticsProvider`、`RateLimitScenario.ANSWER_SUBMIT`、`ErrorCode` 全部已就位。
4. 核对跨模块约束：C 的投影已固定 5 类事件的处理方式；A 的快照按最后一条 `ROUND_OPENED` 的序号找轮次，因此开题事件必须与轮次行同事务。
5. 产出 4 份文件：`b-member-plan.md`、`b-member-task-board.csv`、`b-member-progress.md`、工作区根目录的分析报告 docx。
6. 确认基底 docx 与 `repo/docs/spec/*.docx` SHA256 一致，不存在契约版本漂移。

**未完成**：业务代码 0 行；未运行 `mvnw verify`（本机 JDK 25 与 enforcer `[17,18)` 冲突）。

---

### 第 1 轮 · 2026-12-11 · 实现 15 个接口并完成 MySQL 验证

**本轮目标**：按计划完成 P0～P4 与 P6，把 15 个接口做到"集成测试全绿"。

**完成**

1. **环境准备**：本机 JDK 17（`C:\Users\pc\.seatkeeper-tools\jdk-17.0.21.1+2`）+ Maven 3.9.9 构建通过；Docker Hub 不可达，改用本机 MySQL 8.4.9 独立实例（端口 3307，库 `classroom_it`）执行真实 MySQL 集成测试。
2. **迁移**：`V201__question_round_lookup_indexes.sql`（题库列表索引 + 自动截止巡检索引），在空库上由 Flyway 成功执行。
3. **题库**（API-07～11）：`QuestionModels/QuestionRules/QuestionRepository/QuestionService/QuestionController`。
4. **轮次**（API-23～28）：`RoundModels/RoundRepository/OptionOrder/RoundService/RoundController`，开题同事务冻结名单、版本、截止与选项顺序并追加 `ROUND_OPENED`。
5. **作答**（API-29/30/32）：`AnswerModels/AnswerRepository/AnswerService/AnswerController`；判定顺序为"幂等 → 已有答案 → 截止 → 资格/选项"，答案 `room_seq` 与事件序号一致。
6. **统计**（API-31）：`StatisticsService/StatisticsStore/RedisStatisticsStore/NoStatisticsStore/StatisticsController`，含 `minSeq` 覆盖判定与 `freshness`。
7. **跨模块**：`RoundStatisticsProviderAdapter`（接入 C 的推送）、`AnswerFacts`（给 G 的事实入口）、`RoundAutoCloser` + `RoundSchedulingConfiguration`、`app.rounds.*` 配置与测试 profile 关闭开关。
8. **测试**：新增单元测试 3 个类（15 项）与集成测试 11 个类（46 项）。
9. **状态同步**：`docs/api-status.json` 15 条改为"已实现（MySQL验证）"，`node tools/sync-contract-index.mjs` 与 `node tools/check-contract.mjs` 通过（47 接口一致）。

**证据位置**
- 代码：`backend/src/main/java/edu/classroom/question/`、`backend/src/main/java/edu/classroom/answer/`
- 迁移：`backend/src/main/resources/db/migration/V201__question_round_lookup_indexes.sql`
- 测试：`backend/src/test/java/edu/classroom/{question,answer}/`、`backend/src/test/java/edu/classroom/integration/{QuestionIT,RoundIT,AnswerIT,StatisticsIT,StatisticsCacheIT,DeadlineRaceIT,RoundsTestSupport}.java`
- 报告：`docs/test-reports/b-member-verification.md`
- 交接：`docs/b-member-handoff.md`

**本轮发现并修掉的问题**
1. 幂等创建题目时先做知识点归属校验会让"同键重放"在知识点被改动后失败；已把校验保持在 execute 之外但只做只读判断（无状态副作用）。
2. `StatisticsService` 里把已经是 `UUID` 的 `roundId` 又 `UUID.fromString` 一次，编译期发现并修正。
3. 测试断言两处写错：MySQL 的 JSON 列会重排对象（不能按原文本断言）；同键并发重试的回执本来就应当相同（不是互不相同）。
4. 数据库共享导致 `COUNT(*)` 断言受其他用例影响；改为增量断言，所有断言按 `room_id`/`round_id` 收敛。

**未完成 / 阻塞**
- B-22（E/F 页面联调）、B-23（G 诊断联调）等待对方交付。
- 真实 Redis 的键与 TTL 当时未验证（无实例），用内存实现验证了覆盖判定逻辑；已在第 2 轮用 `redis:7.4` 容器补齐。

**下一轮目标**
1. E 交付教师端后，联调题库编辑、发题、统计图与明细。
2. F 交付学生端后，联调"提交 → 断线 → 查询本人答案 → 原键重试"。
3. G 交付 API-44/45 后，用 `AnswerFacts` 对齐诊断分子分母与配对样本。
4. H 在 Compose 环境验证 `RedisStatisticsStore` 与双实例自动截止。

---

## 第 2 轮 · 2026-12-12 · 补齐全套"可独立完成"的验证面

**背景**：第 1 轮结束时把 5 项标为"未运行/依赖他人"，复核后确认其中多数其实不需要任何人配合，属于我自己没做完，不是外部阻塞。

**完成**
1. **真实 Redis**：Docker Hub 不可达，但镜像站 `docker.m.daocloud.io` 可用；用 `redis:7.4` 容器（16379）跑通 `RedisStatisticsStoreIT` 5 项——键前缀 `classroom:stats:`、TTL、完整替换、未知轮次未命中、Redis 不可用降级。用例用环境变量开关，未配置时自动跳过，CI 可按同一方式启用。
2. **给 G 的 `AnswerFacts`**：之前交付但零测试；新增 `AnswerFactsIT` 2 项（冻结名单/计数/已公布轮次/未知轮次/空输入）。
3. **C 的统计 SPI**：新增 `StatisticsPushIT` 2 项，验证推送载荷、覆盖序号、无已发布轮次为空、非本课堂教师为空、只取最近发布轮次（WS 传输由 C 的用例覆盖）。
4. **200 人规模**：新增 `RoundScaleIT`，200 名学生冻结（`eligible_count=200` 契约上界）并并发提交，200 条作答、序号唯一、统计 200/200。
5. **跨实例自动截止**：同一用例类中用两个线程并发调用 `autoClose`，只产生一条 `ROUND_CLOSED`。
6. **边界与分页**：新增 `RoundsEdgeCaseIT` 4 项（题库分页+知识点过滤、教师可见 DRAFT、LEFT 仍可读本人历史但不能再提交、多选无部分得分）。

**结果**：单元 161 项、集成 85 项（B 新增 46 项）在空库重建后一次运行全部通过。

**仍未完成（确实依赖他人/部署环境）**
- 两个真实应用进程的跨节点演练（H 的 Compose）；同 JVM 双线程已验证锁语义。
- 端到端延迟分位数（H 的压测）。
- E/F 页面与 G 的诊断接口联调。

## 第 3 轮 · 2026-12-15 · 合入 main 并跑通全员链路

**背景**：工作区新增 `成员外部递交文件/`（阻塞优先级、F 交接、H 交接），说明 main 已推进到 F/G/H/D/C 交付，B 的 15 个接口是当前唯一缺口。

**完成**
1. 把 B 的实现 rebase 到 `main`（`0e52a99` → 最终 `2113323`），解决 4 处冲突（`application.yml`、`application-test.yml`、`tools/contract-index.mjs`、`docs/module-handoffs.md`）：保留 A 的 `app.rtc.*` 与 D 的 `app.interaction.*`，叠加 B 的 `app.rounds.*`；交接表用 main 版本重新生成。
2. 采用 A 新增的 `EventAppender.appendSequenced`：答案与 `ANSWER_ACCEPTED` 共用同一个序号函数，删除“锁内预估序号”的旧做法与断言。
3. 全套验证：单元 202 项、集成 110 项（B 新增 46 项）通过。
4. 新增 `tools/smoke-answers.mjs`：一条命令跑通「知识点(G) → 建题 → 课堂/加入 → 开题 → 5 人作答 → 统计 → 第 6 人越权 → 截止/公布 → 二测 → 诊断」，46 项断言全部通过，并把样例课堂写入 `artifacts/sample-classroom.json`。
5. 用 H 的 `tools/reconcile.mjs --no-db` 对样例课堂对账：C2/C5/C6 通过；C7 用同口径人工核对 API 回执 11 = 数据库 11。

**发现**
- main 已包含 G 的 API-44/45 与知识点接口，B 的真实二次测验场景可直接验证：配对 5 人、60%→80%、+20 个百分点，诊断样本 11、正确率 8/11、状态 CONSOLIDATE，均与我方统计一致。
- F 的提交状态机（原键重试、先查 `answers/me`）与我的回执语义一致；F 唯一需要的三个接口已可用。

**仍未完成**
- 页面级联调（E/F 浏览器）与 Compose 双实例下的 H 工具全量（C1/C3/C4/C7 需 compose 的 mysql 容器）。
- 压测与 P99。

## 第 4 轮 · 2026-12-17 · 合入 fa3fb6d 并交付验收报告

**背景**：E 的交接报告（main 基线 fa3fb6d）指出 B 的接口仍 404；fa3fb6d 比本地基线新，含 G 的诊断配置化与回放播放器。

**完成**
1. 合入 fa3fb6d 的 G/回放文件（18 个）并重新应用 B 的 `app.rounds.*` 配置、契约状态与交接表。
2. 全套验证：单元 208 项、集成 113 项通过；契约检查通过。
3. 重启 18080 后端复跑 `tools/smoke-answers.mjs`：全部通过，样例课堂 `321e0cc4-…`，加入码 479742；`reconcile --no-db` C2/C5/C6 通过；C7 口径人工核对 11 = 11。
4. 按 E/F/H 报告的格式重写 `docs/b-member-handoff.md`，并生成工作区根目录 `b-member-handoff.md` 作为提交版。

**结论**：B 的实现与数据面验收完成；剩余 E/F 浏览器联调、H 的 Compose 对账与压测。

## 四 记录模板（每轮照抄）

```
### 第 N 轮 · YYYY-MM-DD · 一句话主题

**本轮目标**：

**完成**（逐条，带文件路径）
1.

**未完成 / 放弃**（写原因）

**证据位置**（命令 + 输出文件 + 测试类）

**阻塞变化**（新增/解除，对应第二节编号）

**下一轮目标**
```

---

## 五 状态词的判定标准

| 状态 | 允许写入的证据 |
|---|---|
| 待开始 | — |
| 进行中 | 分支名 + 本轮改动的文件清单 |
| 已完成（单测） | 对应 `*Test` 类名 + 本地运行输出 |
| 已完成（MySQL） | `-Pintegration verify` 输出 + 通过数量 |
| 已完成（联调） | 联调脚本输出或页面截图 + 对接成员确认 |
| 阻塞 | 第二节表格中的条目编号 + 绕行方案 |

---

## 六 交付收尾检查表（P6 用）

- [x] 15 个接口在 `docs/api-status.json` 改为"已实现（MySQL验证）"
- [x] `node tools/sync-contract-index.mjs` 已执行，`docs/module-handoffs.md` 已更新
- [x] `node tools/check-contract.mjs` 通过（47 接口、引用、负责人、交接表一致）
- [x] `mvn verify` 与 `-Pintegration verify` 全绿，输出存档
- [x] `docs/b-member-handoff.md` 已写
- [x] `docs/test-reports/b-member-verification.md` 已写
- [x] 计划书 10.3 的 T02/T03/T04/T05/T07/T11/T13 均有对应测试类
- [x] 给 G 的 `AnswerFacts` 接入说明已交付（见交接文档）
- [x] 风险清单（计划文档第九节）逐条确认已规避






