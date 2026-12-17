# B 模块验证记录（2026-12-11）

## 环境

| 项目 | 值 |
|---|---|
| 代码基线 | `interactive-classroom` @ `fa3fb6d`（main，含 F/G/H/D/C 交付与 G 诊断配置化）+ B 的实现（分支 `b/question-answer`） |
| JDK | Microsoft OpenJDK 17.0.21.1（`C:\Users\pc\.seatkeeper-tools\jdk-17.0.21.1+2`） |
| Maven | Apache Maven 3.9.9（`C:\Users\pc\.seatkeeper-tools\apache-maven-3.9.9`） |
| 数据库 | MySQL 8.4.9 本机独立实例，端口 3307，库 `classroom_it`（空库由 Flyway 重建） |
| 容器 | 未使用。本机 Docker 可用但 Docker Hub 不可达（`registry-1.docker.io` 超时），改用 `CLASSROOM_TEST_DB_URL` 指向本机库，符合 [运行与验收](../testing.md) 的"已有本机 MySQL 时运行集成测试"路径 |
| 本机库的建立方式 | 用已安装的 MySQL 8.4 二进制初始化独立数据目录（`mysqld --initialize-insecure`），以 `--defaults-file` 启动在 3307 端口，库名 `classroom_it`、账号 `classroom`。测试库可随时 `DROP DATABASE classroom_it; CREATE DATABASE classroom_it;` 重建，保证"空库一次运行" |
| 操作系统 | Windows 10/11，PowerShell |
| 网络 | Maven Central 可达；Docker Hub 不可达 |

## 执行的命令

```powershell
$env:JAVA_HOME = 'C:\Users\pc\.seatkeeper-tools\jdk-17.0.21.1+2'
$env:CLASSROOM_TEST_DB_URL = 'jdbc:mysql://127.0.0.1:3307/classroom_it?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:CLASSROOM_TEST_DB_USER = 'classroom'
$env:CLASSROOM_TEST_DB_PASSWORD = '<本机测试库密码>'
# 可选：有真实 Redis 时跑 RedisStatisticsStoreIT，未设置则自动跳过
$env:CLASSROOM_TEST_REDIS_HOST = '127.0.0.1'
$env:CLASSROOM_TEST_REDIS_PORT = '16379'
$env:CLASSROOM_TEST_REDIS_PASSWORD = '<本机 Redis 密码>'
cd repo/backend
mvn.cmd -B -ntp -Pintegration verify          # 单元 + 全部集成测试
node ../tools/check-contract.mjs              # 47 接口与交接表一致
```

## 结果

| 检查 | 结果 |
|---|---|
| `mvn -Pintegration verify`（空库重建后一次运行） | **BUILD SUCCESS** |
| 单元测试（surefire） | **208 项通过**（其中 B 新增 15 项） |
| 集成测试（failsafe） | **113 项通过**（其中 B 新增 46 项） |
| Flyway 迁移（含新增 V201） | 空库上全部执行成功 |
| `node tools/check-contract.mjs` | `PASS: 47 HTTP 接口，引用、写入约定、负责人和交接表一致` |

B 新增测试明细：

| 测试类 | 项数 | 覆盖 |
|---|---|---|
| `OptionOrderTest` | 6 | 稳定乱序：与输入顺序无关、跨调用一致、不同学生不同序、关闭乱序保持原序、空密钥拒绝 |
| `GradingTest` | 3 | 单选精确匹配、多选无部分得分、空选择 |
| `QuestionRulesTest` | 6 | 三种题型的选项/正确集合约束、重复 id、最小选项数 |
| `QuestionIT` | 3 | 建题→修订→按版本读取→归档、权限与版本冲突、幂等创建 |
| `RoundIT` | 11 | 全状态流转与事件、开课约束、版本冲突、二次测验三项校验、归档题目不可用、自动截止只转换一次、冻结名单、结课后建轮次被拒、幂等重放不受后续归档影响、结课关闭本轮且仍可公布 |
| `AnswerIT` | 7 | 首答生效与回执查询、同键/不同键重复、改答拒绝、截止语义、选项与资格校验、事件与 Outbox 同事务、明细分页 |
| `StatisticsIT` | 7 | 计数与比率、空样本 null、零分母 null、多选选项次数、`minSeq` 与 `CURSOR_AHEAD`、权限、`throughSeq` 前进 |
| `StatisticsCacheIT` | 1 | 缓存覆盖判定：LIVE → CACHED → 新答案回库 LIVE → 清空后重建一致 |
| `DeadlineRaceIT` | 2 | 5 名学生并发提交序号唯一且全部落库；同键 4 并发只产生一条答案 |
| `AnswerFactsIT` | 2 | 交付给 G 的事实入口：冻结名单、计数、已公布轮次、未知轮次与空输入 |
| `StatisticsPushIT` | 2 | C 的 SPI：推送载荷结构与覆盖序号、无已发布轮次为空、非本课堂教师为空、只推最近发布轮次 |
| `RoundScaleIT` | 2 | 200 名学生冻结与并发提交（唯一序号、统计 200/200）；两个"实例"并发自动截止只转换一次 |
| `RoundsEdgeCaseIT` | 4 | 题库分页与知识点过滤、教师可见 DRAFT/学生不可见、LEFT 保留历史作答权、多选无部分得分 |
| `RedisStatisticsStoreIT` | 5 | **真实 Redis**：键前缀、TTL、完整替换、未知轮次未命中、Redis 不可用降级 |

## 计划书用例对照（B 的数据面）

| 用例 | 我提供的证据 | 说明 |
|---|---|---|
| T02 重复提交 | `AnswerIT.sameKeyReplayAndSameOptionsReturnTheOriginalReceipt`、`DeadlineRaceIT.concurrentRetriesOfTheSameKeyProduceOneAnswer` | 同键同内容、不同键同内容、同键不同内容、不同键改答（`ANSWER_ALREADY_SUBMITTED`） |
| T03 截止竞争 | `AnswerIT.deadlineRejectsNewAnswersButKeepsCompletedReceipts`、`RoundIT.automaticCloseTransitionsOnce` | 以取得写锁后的数据库时间判定；人工与自动截止共用状态判断 |
| T04 提交后宕机 | `AnswerIT.answerEventAndOutboxCommitTogether` | 答案、事件、Outbox 同事务；`answer.room_seq` 与事件序号一致（跨节点补齐由 C 的双实例用例覆盖） |
| T05 消息重复 | `StatisticsCacheIT`、`RedisStatisticsStoreIT.savingAgainReplacesTheWholeSnapshotInsteadOfAccumulating` | 统计完整替换、不做增量累加（真实 Redis 上验证覆盖写） |
| T07 缓存重建 | `StatisticsCacheIT`、`RedisStatisticsStoreIT.unavailableRedisDegradesToCacheMissWithoutThrowing` | 缓存清空后从数据库重算得到同一计数；Redis 不可用时退化为未命中而不影响答题 |
| T09 快照竞态 | `RoundIT.createOpenCloseRevealFlow` | 开题后 A 的 `API-22` 快照能读到同一轮次（`RoundViews.latestPublished`） |
| T11 诊断边界（数据面） | `StatisticsIT`、`AnswerFactsIT` | 分子分母、冻结名单与配对所需事实可核对；规则本身由 G 实现 |
| T13 身份隔离 | `QuestionIT.validationAndAuthorizationAreEnforced`、`AnswerIT.optionAndEligibilityValidation`、`StatisticsIT.statisticsAreTeacherOnly` | 学生不能读他人题目/明细/统计；他人题目 404 |

## 合并 main 后的联动验证（2026-12-17）

B 的实现合入 `main` @ `fa3fb6d` 后重跑全套：单元 **208** 项、集成 **113** 项通过（含 A/C/D/F/G/H 的用例）；同时采用 A 新增的 `EventAppender.appendSequenced`，答案 `room_seq` 与事件序号由同一个序号函数产生，不再靠锁内预估。

| 联动项 | 结果 |
|---|---|
| `tools/smoke-answers.mjs`（新增，B 冒烟） | 知识点(G) → 建题(B) → 课堂/加入(A) → 开题(B) → 5 人作答 → 统计 → 第 6 人越权拒绝 → 截止/公布 → 二测 → 诊断(G)，**全部通过** |
| 统计口径 | submitted=5、correct=3、correctRate=0.6、participationRate=1.0，`throughSeq` 覆盖最后一条答案 |
| 后加入学生 | 开题后加入的 student06 能看题（`eligible=false`），提交返回 403 `NOT_ELIGIBLE` |
| 真实二次测验 | 二测轮次 6 人作答、原 5 人配对：`matchedCount=5`、60% → 80%、+20 个百分点（API-45 由 G 实现） |
| 诊断（G，API-44） | 两轮已公布：`roundCount=2`、`responseCount=11`、`correctCount=8`、`correctRate=0.7273`、状态 `CONSOLIDATE` |
| `tools/reconcile.mjs --no-db`（H 的对账工具） | C2、C5、C6 通过（26 条事件、扫描到上界、学生视角 10/26）；C1/C3/C4/C7 因本地未走 compose 的 mysql 容器而 SKIP |
| C7 同口径人工核对 | 两个轮次 API 回执 11 条 = 数据库 answer 11 条，missing=0、extra=0 |
| 样例课堂（2026-12-17 复跑） | `321e0cc4-8386-4dc1-ba06-ed32e0df8f80`，加入码 `479742`；见 `artifacts/sample-classroom.json` |

## 未运行 / 未覆盖

1. **跨节点（两进程）演练**：自动截止的并发串行化用同一 JVM 的两个线程验证（`RoundScaleIT`），两个真实应用进程的版本仍需 H 在 Compose 环境补一次；逻辑保证是同一课堂写锁 + 锁内状态重查。
2. **真实 Redis 已在本机验证**：用 `redis:7.4` 容器（端口 16379）跑通 `RedisStatisticsStoreIT`（键前缀、TTL、覆盖写、降级）；CI/Compose 环境用 `CLASSROOM_TEST_REDIS_HOST/PORT/PASSWORD` 复现，未设置时该用例自动跳过。
3. **压测与 P99**：`RoundScaleIT` 验证了 200 人规模的功能正确性（200 条作答、序号唯一、统计 200/200），但延迟分位数属于 H 的压测报告。
4. **Docker 固定镜像**：CI 使用 `mysql@sha256:8c23…`（8.0.x），本机为 8.4.9；`FOR UPDATE OF r`、生成列与 JSON 函数在两者中行为一致，但最终以 CI 结果为准。
5. **E/F 页面与 G 的诊断接口**：尚未交付，未联调。

## 结论

B 负责的 15 个接口、5 类事件、统计与缓存重建在**真实 MySQL**上完成端到端验证，未发现未通过的必验用例；计划书 B 行的四项必验交付（题目版本、截止竞争、唯一答案与幂等、统计查询与缓存重建）均有对应测试。上述"未运行"项均依赖其他成员的交付或部署环境，不作为完成判定。






