# G 成员交接说明

G 负责的 HTTP 接口是 API-05、API-06、API-42、API-43、API-44、API-45，以及与 A 共用的 API-22 当前快照、与 C 共用的 API-41 事件分页。接口路径、请求字段和响应模型沿用 `docs/spec/openapi.json`，前端生成类型无需变更。

## 已完成的功能

| 接口 | 行为 |
|---|---|
| API-05、API-06 | 教师维护自己的知识点目录；同键重放返回 200 与 `X-Idempotent-Replay: true`；同名返回 409 `KNOWLEDGE_DUPLICATE`；学生 403；创建与幂等记录在同一事务提交 |
| API-42 | 打开回放：固定 `headSeq`、`firstSeq`（最早保留事件，空课堂为 0）、`durationMs`、`snapshotIntervalEvents=200`、`mediaIncluded=false`；进行中的课堂也可复盘 |
| API-43 | 定位快照：返回不晚于 `atSeq` 的最近快照并按访问者裁剪；`atSeq` 超过上界 409 `CURSOR_AHEAD`，早于保留窗口 410 `CURSOR_EXPIRED`，格式非法 400 `VALIDATION_FAILED` |
| API-44 | 知识点诊断：只统计 `REVEALED` 轮次；样本数、正确率、参与人数、diag-v1 四档结论与推荐题；无已公布轮次时 `items` 为空 |
| API-45 | 二次测验比较：只取两轮均作答的学生配对；没有共同样本时三个比率为 `null`；原轮次/知识点/题目/公布状态不符合时 422 `RETEST_INVALID` |
| 历史快照 | `ReplaySnapshotScheduler` 周期扫描，累计 200 个事件或发生截止/公布/结课切换后补充生成；快照在同一 `REPEATABLE_READ` 视图内写入 |

## 回放与快照的实现约定

- **内部状态格式 `internal-v1`**：`format`、`throughSeq`、`room`、`rounds`、`activeRoundId`、`answers`、`hands`、`calls`、`messages`、`generatedAt`。它是完整内部状态，出站时才按访问者裁剪，因此同一行快照可以服务教师、学生和历史公布状态。
- **序号 0 的初始快照**沿用 A 在课堂创建事务里写入的视图形状（`room` + 空集合）。`RoomStateCodec` 按“只有 `room` 的空历史状态”读取它，不回退到当前 `classroom` 行，历史标题/容量不会被后来的修改替换。
- **唯一的事件→状态函数**是 `RoomStateApplier`。快照生成与回放重建调用同一个函数，状态推进只依赖 `room_event` 的 `roomSeq` 顺序，不依赖 broker 投递顺序。
- **历史权限**由 `RoomStateProjector` 负责：`joinCode` 只给拥有者；标准答案与 `isCorrect` 只在 `ROUND_REVEALED` 之后可见；教师收到统计，学生只收到本人答案；举手只保留 `WAITING`；通话与文字只给双方；最近 50 条文字按 `roomSeq` 升序。
- **选项顺序**取 `round_eligibility.option_order`。开题时冻结、之后不可变，因此读取当前表与读取历史值等价，不需要在每个快照里复制 200 份顺序。
- **API-43 返回快照本身**（`snapshotSeq`），不把状态提前推进到 `atSeq`。客户端随后用 `GET /events?afterSeq=snapshotSeq&untilSeq=headSeq` 按页补齐并自行重放。这样同一份快照不会因请求序号不同而产生不同内容，也符合接口文档 6.3 的流程。
- **并发写入**：`room_snapshot` 主键 `(room_id, through_seq)` 去重，重复生成是空操作；两个实例同时扫描只会多算一次，不会写出互相矛盾的行。生成事务不触碰 `classroom_writer`，不参与业务锁顺序。
- **索引**：G 本轮未新增迁移。回放定位由 `room_snapshot` 主键覆盖，诊断聚合走 `ix_round_room` 与 `ix_answer_page`，候选题走 `ix_question_owner`；将来实现事件保留窗口清理时再按 V700 段补快照边界索引。

## 诊断与二次测验规则（diag-v1）

| 条件 | 结论 |
|---|---|
| 有效作答 < 5 | `INSUFFICIENT`，只提示继续收集，未作答不计为作答错误 |
| 正确率 < 60% | `REVIEW`，建议重讲并用同知识点新题检查 |
| 60% ≤ 正确率 < 80% | `CONSOLIDATE`，建议用同知识点新题巩固 |
| 正确率 ≥ 80% | `STABLE`，理解较稳定 |

阈值用整数交叉相乘比较（`correct*100` 对 `responses*60` / `responses*80`），避免 60%/80% 边界上的浮点误差。推荐题按同知识点、本课堂未使用、未归档筛选，再按 `created_at`、`question_id` 排序取前 3。

二次测验的前置条件：`roundId` 指向的轮次已 `REVEALED` 且 `source_round_id` 非空；原轮次属于同一课堂且已 `REVEALED`；两轮题目不同、题目版本的知识点相同。变化百分点为两名共同样本正确率之差乘 100，保留 1 位小数。

## 与各成员的接入点

| 对接成员 | 已使用的入口 | 接续工作 |
|---|---|---|
| A | `RoomAccess`、`ClassroomWriter`、`RoomRepository`、序号 0 快照、`RoomSnapshotService.Snapshot` | 若调整快照模型或序号 0 的 `state_json` 形状，必须同步 `RoomStateCodec` 与 `RoomStateProjector`；API-22 与回放投影要保持同一裁剪口径 |
| B | `question`、`question_version`、`question_round`、`round_eligibility`、`answer` 五张表 | 发布轮次必须在同一事务写 `ROUND_OPENED` 且携带完整 `round`（含 `solution`、`eligibleCount`、冻结版本）；截止/公布追加 `ROUND_CLOSED`/`ROUND_REVEALED`；答案事件要带 `userId` 与 `answer`（`isCorrect` 可为 `null`，回放会按冻结答案重算） |
| C | `RoomEventRepository`、`EventType` 15 类事件、API-41 分页 | 事件 payload 形状以 `EventVisibilityProjector` 读取的字段为准；回放不消费心跳、`stats.updated`、SDP/ICE；事件被清理时必须先落快照并推进 `firstSeq`，否则 `CURSOR_EXPIRED` 判断会失效 |
| D | `HAND_RAISED`、`HAND_CANCELLED`、`CALL_CHANGED`、`CALL_TEXT` | 事件中的 `hand`/`call`/`message` 要带完整字段（`queueSeq`、`displayName` 可缺省，回放会从 `app_user` 补姓名）；被邀请时发送 `CALL_CHANGED` 即可让举手离开等待队列 |
| E | API-42/43/44/45 | 教师端诊断卡显示 `reason` 原文与推荐题；回放页按 `manifest.headSeq` 固定上界，公布新内容后重新打开；定位后从 `snapshotSeq` 起补事件 |
| F | API-42/43 与 API-41 | 学生端回放不需要新接口；历史公布前 `solution`/`isCorrect` 为 `null`，界面按此显示 |
| H | `app.replay.*` 配置、`room_snapshot` 行数 | 快照约每 200 个事件一行、包含课堂全部答案，需计入备份与磁盘评估；关闭 `snapshot-enabled` 不影响正确性，只影响回放定位速度 |

## 配置项

```yaml
app:
  replay:
    snapshot-enabled: true       # 关闭后不启动扫描线程，API 仍从序号 0 重建
    snapshot-interval-events: 200
    snapshot-scan-ms: 2000
    snapshot-batch: 50
```

扫描使用独立的 `replayTaskScheduler`，不与 Outbox 发布、2 秒补偿巡检争用线程。

## 本地验证

- 单元测试：`DiagnosisRulesTest`、`RetestCalculatorTest`、`RoomStateApplierTest` 共 20 项。
- 真实 MySQL 集成测试：`KnowledgePointIT`、`DiagnosticsIT`、`RetestComparisonIT`、`ReplayIT` 共 19 项。
- 命令、环境与逐条结果见 [G 模块验证记录](test-reports/g-member-verification.md)。

## 已知边界

1. B 的题库/轮次/答案 HTTP 接口、D 的举手连麦接口尚未实现。G 的诊断、比较与回放直接读契约表与真实事件，B/D 接线后不需要改 G 的代码；测试夹具 `ReplayFixtures` 只用于测试，不注册替代接口。
2. 事件保留窗口清理尚未实现，因此 `firstSeq` 目前通常是 1，`CURSOR_EXPIRED` 只在事件被裁剪后才会出现；清理作业需要先生成覆盖清理边界的快照。
3. 回放不重现媒体、心跳与统计推送（符合契约），页面重放的是题目、作答、队列、通话状态与文字。
4. 快照是完整状态而不是增量，单课堂事件数很大时行体积会增长；当前演示规模（200 人、十余轮）可直接使用。
