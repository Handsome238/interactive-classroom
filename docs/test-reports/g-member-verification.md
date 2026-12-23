# G 模块验证记录

日期：2026-12-10。环境：Windows、JDK 21.0.6（`pom.xml` 的 enforcer 目标为 17，本机以 `-Denforcer.skip=true` 运行）、Maven 3.9（IDE 自带）、MySQL Community Server 8.0.46。集成测试使用专用库 `classroom_it`，Flyway 执行 V001、V101、V102；G 未新增迁移。

## 后端结果

执行 `mvnw -B -ntp -Pintegration verify` 完整套件：**166 项单元测试 + 58 项真实 MySQL 集成测试全部通过，0 失败、0 跳过**。其中 G 新增 20 项单元测试和 19 项集成测试。报告位于 `backend/target/surefire-reports` 和 `backend/target/failsafe-reports`。

| 测试类 | 数量 | 验证内容 |
|---|---:|---|
| DiagnosisRulesTest | 8 | 0/4/5 份样本边界、59/60/79/80% 阈值、空分母、百分比格式、非法计数 |
| RetestCalculatorTest | 6 | 无共同样本时三个比率为 null、共同样本正确率与百分点、下降与持平、小数位、解释长度 |
| RoomStateApplierTest | 6 | 开题成为进行中轮次、答案推进状态、截止/公布的状态与版本、省略 `isCorrect` 时按冻结答案重算、邀请使举手离开队列、撤销举手、文字顺序、缺少基线轮次时报错 |
| KnowledgePointIT | 6 | 创建/列表/同键重放、同教师同名冲突、跨教师隔离、描述缺省、学生与非法字段拒绝、按名称排序 |
| DiagnosticsIT | 5 | 4 份样本仍 INSUFFICIENT、未公布轮次不计入、5 份 80% 为 STABLE、空课堂返回空列表、推荐题筛选与排序、越权 |
| RetestComparisonIT | 3 | 共同样本配对与百分点、无共同样本、六类非法二次测验与越权 |
| ReplayIT | 5 | 回放清单字段、公布前/后学生可见性、回放重建与快照/实时视图一致、序号 0 投影、越界与格式错误、KICKED/LEFT 访问权 |

## 用例映射

| 计划书/接口文档用例 | 覆盖位置 |
|---|---|
| T11 诊断边界（0、4、5 份样本及 59/60/79/80%） | `DiagnosisRulesTest`（全部 8 项）+ `DiagnosticsIT.fewerThanFiveSamplesStayInsufficient...`、`fiveSamplesAtEightyPercentAreStable` |
| I14 空分母返回 null、阈值精确归类 | 同上，含 `emptySampleIsInsufficientWithNullRate...`、`fiftyNinePercentReviewsButSixtyConsolidates` |
| I15 只有部分学生两次均作答 | `RetestCalculatorTest` + `RetestComparisonIT.comparesOnlyStudentsWhoAnsweredBothRounds`（5 人中 2 人配对，0%→100%，+100 个百分点） |
| T12 回放重建与同序号快照一致 | `ReplayIT.rebuildFromInitialSequenceMatchesStoredSnapshotAndLiveView`：同一课堂分别用“序号 0 + 全量事件”和“持久快照”投影，与 API-22 实时视图逐字段比较（去掉 `generatedAt`） |
| I16 公布前后答案可见性 | `ReplayIT.snapshotBeforeRevealHidesTheSolutionFromStudentsAndRevealExposesIt`：CLOSED 时学生 `solution`、`isCorrect`、`statistics` 均为 null；REVEALED 后可见 |
| 权限隔离 | `KnowledgePointIT`（学生 403、跨教师隔离）、`DiagnosticsIT`（非拥有者 403）、`ReplayIT`（KICKED 403、LEFT 允许回放） |
| 契约一致性 | `node tools/check-contract.mjs` 通过：47 项接口、引用、幂等/CSRF 声明、负责人与交接表一致 |

一致性测试的具体做法：课堂依次写入 `ROOM_STARTED`、`ROUND_OPENED`、两条 `ANSWER_ACCEPTED`、一条 `HAND_RAISED`、`ROUND_CLOSED`、`ROUND_REVEALED`。此时只有序号 0 的初始快照，`RoomStateService.replayFromInitial` 必须完全靠事件重建；随后 `ReplaySnapshotService.generate` 写入 headSeq 快照，`ReplayService.locate` 返回该快照。三份投影（重建、快照、API-22 实时视图）在教师与学生两个视角下逐字段相等，重复生成返回 `false`。

## 配置与运行说明

- 本机没有 Docker，集成测试通过已有 MySQL 提供 `classroom_it` 库运行；命令与 CI 相同：
  ```powershell
  $env:CLASSROOM_TEST_DB_URL = 'jdbc:mysql://127.0.0.1:3306/classroom_it?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
  $env:CLASSROOM_TEST_DB_USER = '<测试账号>'
  $env:CLASSROOM_TEST_DB_PASSWORD = '<测试密码>'
  cd backend; .\mvnw.cmd -B -ntp -Pintegration verify
  ```
- JDK 21 下 Mockito 的内联 mock maker 需要显式代理，否则 `AuthControllerTest`、`RoomPresenceTest` 等既有用例在初始化阶段就会失败（与业务代码无关）。本机用 `-DargLine=-javaagent:byte-buddy-agent-<version>.jar` 运行；CI 使用 JDK 17，不需要该参数。
- `app.replay.snapshot-enabled=false`（`application-test.yml` 中的测试配置）只关闭周期扫描；`ReplaySnapshotService.generate` 由测试直接调用，`ReplayIT` 仍覆盖生成路径。
- 前端未改动，OpenAPI 未变更，`src/shared/api/generated.ts` 不需要重新生成。2026-12-11 在本地补跑 `npm run api:check`（契约与生成类型一致）、`npm run build`（Vite 构建通过）与 `npm test`（9 个文件、39 项通过），全部通过。

## 2026-12-17：回放播放控制（联调清单 P1）

按 2026-12-14 阻塞清单中 G 的 P1“补齐两端的回放操作”，新增共用播放控制器并接入学生页：

- 新增 `frontend/src/features/replay/replay-player.ts`（`ReplayPlayer`）、`replay-source.ts`、`use-replay-player.ts`、`ReplayControls.vue`；`ReplayPage.vue` 改为复用这些模块，教师页按同一方式接入。
- `replay-player.test.ts` 9 项：1500 条事件下 `seek('1234')` 精确落到 1234、活动轮次为 `r-1230`；越界与非法序号只提示、不改位置；`step(±1)` 步进；播放按 `occurredAt` 间隔推进、暂停后不推进、倍速 2x 与播放中切回 1x 的剩余时间换算；到 `headSeq` 自动停止；权限过滤后空事件仍推进扫描上界。
- 前端完整套件 17 个文件、82 项通过（上一版 73 项 + 新增 9 项）；`npm run typecheck`、`npm run build` 通过。
- 后端与 OpenAPI 未改动，未重跑 MySQL 集成；无新接口、无新迁移。教师路由与页面由 E 接入，复用同一控制器与控件。

## 2026-12-17：诊断规则配置化（联调清单 P2）

按 2026-12-14 阻塞清单中 G 的 P2“把诊断规则与计划书对齐”：

- 新增 `DiagnosisProperties`（`app.diagnosis.rule-version`、`min-responses`、`review-below`、`consolidate-below`）和 `DiagnosisConfiguration`；`DiagnosisRules` 不再持有写死的 5/60%/80% 与 `diag-v1`，判定改为按传入阈值用万分比整数比较；`DiagnosticsService` 注入配置，API-44 的 `ruleVersion` 返回配置值。
- 配置在启动时校验：`review-below < consolidate-below`，两者在 0..1；`min-responses ≥ 1`。默认值与计划书一致（diag-v1、5 份、60%、80%）。
- 测试：`DiagnosisRulesTest` 11 项（原 8 项的 0/4/5 份与 59/60/79/80% 边界保留，新增配置阈值改变结论、提示语带配置门槛、非法阈值）；新增 `DiagnosisPropertiesTest` 3 项；新增 `DiagnosisConfigurationIT`（用 `@TestPropertySource` 覆盖为 2 份、60%/90%、`diag-test`，2 份 50% 由 INSUFFICIENT 变为 REVIEW，验证配置真正生效）。原有 `DiagnosticsIT` 5 项保持通过。
- 后端单元测试 193 项通过；本地 MySQL 上 `DiagnosisConfigurationIT` 1 项、`DiagnosticsIT` 5 项通过。无新接口、无迁移。
- `application.yml` 增加 `app.diagnosis` 默认值；交接说明与验证记录同步。

## 2026-12-17：回放样例（联调清单 P1）

按 2026-12-14 清单 G 的 P1“给 E、F 一份可复查的回放样例”：

- 新增 `ReplaySampleIT`（2 项）：固定课堂共 10 个事件（开题、两条作答、举手、点名、接受、文字、截止、公布），在 #2/#4/#5/#6/#8/#9/#10 七个检查点分别用“序号 0 + 全部事件”和“最近快照 + 后续事件”重建，教师与学生 s1 两个视角逐字段相等；另含可手算的二测配对（3 人配对，原题 2/3 → 二测 3/3，+33.3 个百分点，只答二测的第 4 人不计入）。
- `ReplayFixtures` 增加 `CALL_CHANGED`（邀请/接受）与 `CALL_TEXT` 的建表加事件方法，payload 字段与 D 的实现一致；快照在 #5 与 #10 各生成一次。
- 结果：`ReplaySampleIT` 2 项通过；序号表、每个检查点的预期与手算过程见 [回放样例](g-replay-sample.md)。
- 样例使用固定夹具（B 的 HTTP 接口未接通），B 接通后用真实课堂复跑同一核对。

## 2026-12-23：真实课堂复验与 G1/G2 自测

按 2026-12-18 清单 G 的“自测准备”：

- 新增 `ReplayRealClassroomIT`：知识点走 G 的 API-06，题目/轮次/作答走 B 的真实 HTTP 接口，举手/点名/接受/文字走 D 的真实 HTTP 接口；开题时 5 名学生，开题后第 6 人通过 API-18 加入。七个检查点的回放在教师、s1、s4 三个视角逐字段一致；公布前学生 `solution`/`isCorrect` 为 `null`。API-45 实测 `matchedCount=5`、60% → 80%、+20 个百分点；API-44 实测两轮 11 份、8 份正确、6 人参与、`CONSOLIDATE`。
- `DiagnosticsIT` 增 2 项：6 人获得资格、5 人作答时只按 5 份计算（4/5 = 80%，未作答不算错）；已公布轮次无人作答时 `correctRate=null`、`INSUFFICIENT`（分母为空）。
- `RetestComparisonIT` 增 1 项：团队 6 人样例；共同作答名单为 s1～s5（s6 只答二测不计入）；两轮诊断 11 份、8 份正确。
- 在最新 main（`600a3c9`）上重跑 G 的 7 个集成测试类共 26 项：全部通过；`node tools/check-contract.mjs` 通过。
- 文档同步：`g-replay-sample.md` 增加真实课堂复验与 G1/G2 对照表。

## 未覆盖与边界

1. **事件保留窗口清理**：`CURSOR_EXPIRED` 分支已实现，但本轮没有构造“事件被裁剪”的数据库状态，因此没有实测样本；清理作业需要先生成覆盖边界的快照，属于后续工作。
2. **双实例回放**：回放与诊断是只读 HTTP 接口，共享数据库；本轮没有在 app-a/app-b 各连一次验证，因为 C 的双实例 IT 已覆盖会话与事件链路，G 的查询不依赖实例本地状态。
3. **规模**：测试数据为 2～5 名学生的小课堂；“200 人、十余轮”的快照体积与生成耗时只在设计上评估，未纳入本轮测量（属 H 的性能验收）。
4. **事件字段约定**：诊断、比较与回放读取事件表与契约表；B/D 已接通并用真实接口复验（`ReplayRealClassroomIT`）。后续改动事件 payload 仍需保持 [G 成员交接说明](../g-member-handoff.md) 列出的字段形状，测试夹具 `ReplayFixtures` 只建数据、不注册替代接口。
