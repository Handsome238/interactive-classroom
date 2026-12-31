# G 成员交接说明

G 负责的 HTTP 接口是 API-05、API-06、API-42、API-43、API-44、API-45，以及与 A 共用的 API-22 当前快照、与 C 共用的 API-41 事件分页。接口路径、请求字段和响应模型沿用 `docs/spec/openapi.json`，前端生成类型无需变更。

## 已完成的功能

| 接口 | 行为 |
|---|---|
| API-05、API-06 | 教师维护自己的知识点目录；同键重放返回 200 与 `X-Idempotent-Replay: true`；同名返回 409 `KNOWLEDGE_DUPLICATE`；学生 403；创建与幂等记录在同一事务提交 |
| API-42 | 打开回放：固定 `headSeq`、`firstSeq`（最早保留事件，空课堂为 0）、`durationMs`、`snapshotIntervalEvents=200`、`mediaIncluded=false`；进行中的课堂也可复盘 |
| API-43 | 定位快照：返回不晚于 `atSeq` 的最近快照并按访问者裁剪；`atSeq` 超过上界 409 `CURSOR_AHEAD`，早于保留窗口 410 `CURSOR_EXPIRED`，格式非法 400 `VALIDATION_FAILED` |
| API-44 | 知识点诊断：只统计 `REVEALED` 轮次；样本数、正确率、参与人数、按 `app.diagnosis` 配置的四档结论与推荐题；无已公布轮次时 `items` 为空 |
| API-45 | 二次测验比较：只取两轮均作答的学生配对；没有共同样本时三个比率为 `null`；原轮次/知识点/题目/公布状态不符合时 422 `RETEST_INVALID` |
| 历史快照 | `ReplaySnapshotScheduler` 周期扫描，累计 200 个事件或发生截止/公布/结课切换后补充生成；快照在同一 `REPEATABLE_READ` 视图内写入 |

## 权限与错误码

| 访问者 | API-42 | API-43 | API-44 | API-45 |
|---|---|---|---|---|
| 课堂教师 | 200 | 200 | 200 | 200 |
| JOINED 学生 | 200 | 200 | 403 | 403 |
| LEFT 学生（保留回放权） | 200 | 200 | 403 | 403 |
| KICKED 或非本课堂成员 | 403 | 403 | 403 | 403 |
| 不存在的课堂 | 404 | 404 | 404 | 404 |

API-05、API-06 只对教师开放（学生 403），且只读写本人的知识点；API-44、API-45 只对本课堂的拥有者教师开放，其他教师同样是 403。

| 接口 | 独有错误 |
|---|---|
| API-06 | 409 `KNOWLEDGE_DUPLICATE`；409 `IDEMPOTENCY_CONFLICT`（同键不同内容）；400 `VALIDATION_FAILED` |
| API-43 | 409 `CURSOR_AHEAD`（`atSeq` 超过上界）；410 `CURSOR_EXPIRED`（`atSeq` 早于保留窗口）；400 `VALIDATION_FAILED` |
| API-45 | 422 `RETEST_INVALID`，包括“轮次不存在或不属于本课堂”，这种情况**不返回 404** |

通用错误仍由公共层输出：401 `AUTH_REQUIRED`、403 `FORBIDDEN`、429 `RATE_LIMITED`、503 `DEPENDENCY_UNAVAILABLE`、500 `INTERNAL_ERROR`。

## 回放与快照的实现约定

- **内部状态格式 `internal-v1`**：`format`、`throughSeq`、`room`、`rounds`、`activeRoundId`、`answers`、`hands`、`calls`、`messages`、`generatedAt`。它是完整内部状态，出站时才按访问者裁剪，因此同一行快照可以服务教师、学生和历史公布状态。
- **序号 0 的初始快照**沿用 A 在课堂创建事务里写入的视图形状（`room` + 空集合）。`RoomStateCodec` 按“只有 `room` 的空历史状态”读取它，不回退到当前 `classroom` 行，历史标题/容量不会被后来的修改替换。
- **唯一的事件→状态函数**是 `RoomStateApplier`。快照生成与回放重建调用同一个函数，状态推进只依赖 `room_event` 的 `roomSeq` 顺序，不依赖 broker 投递顺序。
- **历史权限**由 `RoomStateProjector` 负责：`joinCode` 只给拥有者；标准答案与 `isCorrect` 只在 `ROUND_REVEALED` 之后可见；教师收到统计，学生只收到本人答案；举手只保留 `WAITING`；通话与文字只给双方；最近 50 条文字按 `roomSeq` 升序。
- **选项顺序**取 `round_eligibility.option_order`。开题时冻结、之后不可变，因此读取当前表与读取历史值等价，不需要在每个快照里复制 200 份顺序。
- **API-43 返回快照本身**（`snapshotSeq`），不把状态提前推进到 `atSeq`。客户端随后用 `GET /events?afterSeq=snapshotSeq&untilSeq=headSeq` 按页补齐并自行重放。这样同一份快照不会因请求序号不同而产生不同内容，也符合接口文档 6.3 的流程。
- **并发写入**：`room_snapshot` 主键 `(room_id, through_seq)` 去重，重复生成是空操作；两个实例同时扫描只会多算一次，不会写出互相矛盾的行。生成事务不触碰 `classroom_writer`，不参与业务锁顺序。
- **索引**：G 本轮未新增迁移。回放定位由 `room_snapshot` 主键覆盖，诊断聚合走 `ix_round_room` 与 `ix_answer_page`，候选题走 `ix_question_owner`；将来实现事件保留窗口清理时再按 V700 段补快照边界索引。

## 客户端接入顺序（E/F）

```text
1. GET /api/v1/rooms/{roomId}/replay
   → 固定本次会话的 headSeq；之后的公布不影响已打开的回放
2. GET /api/v1/rooms/{roomId}/replay/snapshot?atSeq=<目标序号>
   → snapshotSeq + snapshot（不晚于 atSeq 的最近快照，已按访问者裁剪）
3. GET /api/v1/rooms/{roomId}/events?afterSeq=<snapshotSeq>&untilSeq=<headSeq>&limit=200
   → 循环到 hasMore=false，用 scannedThroughSeq 推进游标
4. 按 roomSeq 顺序把事件应用在 snapshot 上，渲染目标时刻的页面
```

- API-43 返回的是**快照本身**，不是“已经推进到 atSeq 的完整状态”，剩余部分由第 3 步补齐；不存在服务端直接给出 `atSeq` 全量状态的接口。
- `events` 可能为空但 `scannedThroughSeq` 前进（权限过滤掉的私有事件），这不是丢包，按扫描上界推进即可。
- `snapshot` 与 API-22 的 `data` 是同一个结构（`RoomSnapshotService.Snapshot`），前端可以直接复用类型。
- `atSeq=0` 返回序号 0 的初始课堂态（`activeRound` 为 `null`），用于“从头播放”。
- `firstSeq`、`headSeq`、`throughSeq`、`roomSeq` 都是十进制字符串，前端用 `BigInt` 比较，不要转成 `Number`。
- 回放中的答案可见性跟随**历史时刻**：定位到公布之前，`solution` 与 `isCorrect` 都是 `null`，不要拿当前课堂的公布状态去覆盖。

## 回放播放控制（E/F 共用）

`frontend/src/features/replay/` 提供一份与页面布局无关的播放控制器，教师页与学生页各接自己的页面：

| 文件 | 作用 |
|---|---|
| `replay-player.ts` | `ReplayPlayer`：打开、精确 `seek(seq)`、`step(±1)`、`play`/`pause`、`setSpeed`；按 `occurredAt` 的间隔推进，到达 `headSeq` 自动停 |
| `replay-source.ts` | `ReplaySource` 接口与 HTTP 实现，对应上面三步接口；测试用内存数据源替换 |
| `use-replay-player.ts` | Vue 薄封装：`const { view, player } = useReplayPlayer({ roomId, viewerId })`，卸载时停止计时器 |
| `ReplayControls.vue` | 可直接复用的控件：上一个/播放/暂停/下一个、倍速、滑块、定位序号输入 |
| `ReplayPage.vue` | 学生页，已接入上述控件与控制器 |

教师页接入（E）：

```ts
const { view, player } = useReplayPlayer({ roomId, viewerId: currentUser.value!.userId })
onMounted(() => { void player.open() })
```

模板里放 `<ReplayControls :view="view" :player="player" />`，轮次、队列、文字按教师页布局渲染；`view.state` 就是 `ReplayState`，`view.status` 是 `idle | loading | paused | playing | error`。

- 播放节奏按事件 `occurredAt` 的间隔除以倍速；同一时间戳的事件按 `roomSeq` 依次应用。`setSpeed` 在播放中按剩余时间换算，不跳变。
- 定位使用 `atSeq` 的最近快照再按页补齐，`[0, headSeq]` 内任意序号都能精确到达；`appliedSeq` 是已经完整应用的扫描上界（权限过滤后的隐藏事件也计入），不会原地打转。
- 不新增接口，后端 API-42/43/41 不变。`replay-player.test.ts` 用 1500 条事件验证：精确到达 1234（活动轮次为 `r-1230`）、越界与非法序号提示、步进、播放/暂停/倍速与到末尾停止。

## 诊断与二次测验规则（默认 diag-v1）

| 条件 | 结论 |
|---|---|
| 有效作答 < 5 | `INSUFFICIENT`，只提示继续收集，未作答不计为作答错误 |
| 正确率 < 60% | `REVIEW`，建议重讲并用同知识点新题检查 |
| 60% ≤ 正确率 < 80% | `CONSOLIDATE`，建议用同知识点新题巩固 |
| 正确率 ≥ 80% | `STABLE`，理解较稳定 |

规则版本、样本门槛和两个分界来自 `app.diagnosis.*`（`rule-version`、`min-responses`、`review-below`、`consolidate-below`），由 `DiagnosisProperties` 绑定并在启动时校验 `0 ≤ review-below < consolidate-below ≤ 1`；API-44 的 `ruleVersion` 返回配置值。修改规则必须同步测试与项目文档。

判定把阈值换算成万分比做整数比较（`correct*10000` 对 `responses*threshold*10000`），避免 60%/80% 边界上的浮点误差。推荐题按同知识点、本课堂未使用、未归档筛选，再按 `created_at`、`question_id` 排序取前 3。

二次测验的前置条件：`roundId` 指向的轮次已 `REVEALED` 且 `source_round_id` 非空；原轮次属于同一课堂且已 `REVEALED`；两轮题目不同、题目版本的知识点相同。变化百分点为两名共同样本正确率之差乘 100，保留 1 位小数。诊断的 `items` 按知识点名称排序；`throughSeq` 是数据覆盖上界，不是“只统计到这个序号”。

## 数据读写

- 写：`knowledge_point`（API-06）、`idempotency_record`（经 `IdempotencyExecutor`）、`room_snapshot`（历史快照）。G 不改其它业务表。
- 读：`knowledge_point`、`question`、`question_version`、`question_round`、`round_eligibility`、`answer`、`room_event`、`room_snapshot`、`classroom`、`classroom_writer`、`app_user`。
- 回放的举手、通话与文字只从持久化事件重建，不读 `hand_raise`、`voice_call`、`call_message` 的当前行，因此历史状态不会被“结束后的清理”改写。

## 与各成员的接入点

| 对接成员 | 已使用的入口 | 接续工作 |
|---|---|---|
| A | `RoomAccess`、`ClassroomWriter`、`RoomRepository`、序号 0 快照、`RoomSnapshotService.Snapshot` | 若调整快照模型或序号 0 的 `state_json` 形状，必须同步 `RoomStateCodec` 与 `RoomStateProjector`；API-22 与回放投影要保持同一裁剪口径 |
| B | `question`、`question_version`、`question_round`、`round_eligibility`、`answer` 五张表 | 发布轮次必须在同一事务写 `ROUND_OPENED` 且携带完整 `round`（含 `solution`、`eligibleCount`、冻结版本）；截止/公布追加 `ROUND_CLOSED`/`ROUND_REVEALED`；答案事件要带 `userId` 与 `answer`（`isCorrect` 可为 `null`，回放会按冻结答案重算） |
| C | `RoomEventRepository`、`EventType` 15 类事件、API-41 分页 | 事件 payload 形状以 `EventVisibilityProjector` 读取的字段为准；回放不消费心跳、`stats.updated`、SDP/ICE；事件被清理时必须先落快照并推进 `firstSeq`，否则 `CURSOR_EXPIRED` 判断会失效 |
| D | `HAND_RAISED`、`HAND_CANCELLED`、`CALL_CHANGED`、`CALL_TEXT` | 事件中的 `hand`/`call`/`message` 要带完整字段（`queueSeq`、`displayName` 可缺省，回放会从 `app_user` 补姓名）；被邀请时发送 `CALL_CHANGED` 即可让举手离开等待队列 |
| E | API-42/43/44/45 | 教师端诊断卡显示 `reason` 原文与推荐题；回放页按 `manifest.headSeq` 固定上界，公布新内容后重新打开；定位后从 `snapshotSeq` 起补事件；播放控件直接复用 `useReplayPlayer` + `ReplayControls` |
| F | API-42/43 与 API-41 | 学生端回放不需要新接口；历史公布前 `solution`/`isCorrect` 为 `null`，界面按此显示；学生页已接入 `ReplayControls` |
| H | `app.replay.*` 配置、`room_snapshot` 行数 | 快照约每 200 个事件一行、包含课堂全部答案，需计入备份与磁盘评估；关闭 `snapshot-enabled` 不影响正确性，只影响回放定位速度 |

## 配置项

```yaml
app:
  replay:
    snapshot-enabled: ${REPLAY_SNAPSHOT_ENABLED:true}   # 关闭后不启动扫描线程，API 仍从序号 0 重建
    snapshot-interval-events: 200
    snapshot-scan-ms: 2000
    snapshot-batch: 50
  diagnosis:
    rule-version: diag-v1
    min-responses: 5
    review-below: 0.60
    consolidate-below: 0.80
```

部署时可用环境变量 `REPLAY_SNAPSHOT_ENABLED=false` 关闭扫描（不影响六个接口的正确性，只影响回放定位速度）。诊断规则调整后必须同步 `DiagnosisRulesTest`、`DiagnosticsIT`、`DiagnosisConfigurationIT` 与本文档；当前默认值保持计划书的 diag-v1、5 份、60%、80%。扫描使用独立的 `replayTaskScheduler`，不与 Outbox 发布、2 秒补偿巡检争用线程。

## 本地验证

- 单元测试：`DiagnosisRulesTest`（11 项，含默认阈值与配置阈值）、`DiagnosisPropertiesTest`（3 项）、`RetestCalculatorTest`（6 项）、`RoomStateApplierTest`（6 项）。
- 真实 MySQL 集成测试：`KnowledgePointIT`、`DiagnosticsIT`、`RetestComparisonIT`、`ReplayIT`、`DiagnosisConfigurationIT`、`ReplaySampleIT`、`ReplayRealClassroomIT` 共 26 项（2026-12-23 在最新 main 上重跑通过）。
- 回放样例的序号表、每个检查点的预期与二测手算过程见 [回放样例](test-reports/g-replay-sample.md)。
- 前端：2026-12-17 在最新 main 上新增回放播放控制相关测试，`npm test`（17 个文件、82 项）、`npm run typecheck` 与 `npm run build` 全部通过；G 未改动 OpenAPI。
- 命令、环境与逐条结果见 [G 模块验证记录](test-reports/g-member-verification.md)。

## 已知边界

1. B 的 15 项题库/轮次/作答接口与 D 的举手/通话接口已合入 main；G 已用真实 HTTP 接口复验回放与诊断（`ReplayRealClassroomIT`）。G 的诊断、比较与回放直接读契约表与真实事件，测试夹具 `ReplayFixtures` 只用于固定样例，不注册替代接口；后续改动事件 payload 时仍需保持下方接入点列出的字段形状。
2. 演示期间保留完整历史。测试库模拟裁剪至 K 时，先保存 K 对应的完整快照。API-43 对早于 K 的请求返回 410，包含序号 0。若仅剩末尾快照，API-42 的 `firstSeq` 和 `headSeq` 均指向该快照。
3. 回放不重现媒体、心跳与统计推送（符合契约），页面重放的是题目、作答、队列、通话状态与文字。
4. 快照是完整状态而不是增量，单课堂事件数很大时行体积会增长；当前演示规模（200 人、十余轮）可直接使用。
