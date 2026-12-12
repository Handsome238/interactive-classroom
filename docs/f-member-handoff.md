# F 成员交接说明

F 负责学生端与共享前端通信层，对应计划书表 8 的四项：加入课堂、答题交互、待确认恢复、个人选项视图、WebSocket 客户端。

F **没有独占的 HTTP 接口**，接入的是 A/B/C/D/G 已有的契约；后端不需要为前端新增路由。页面与组件全部在 `frontend/src`，未改动 OpenAPI 与生成类型。

## 已完成的功能

| 模块 / 入口 | 实现内容 |
|---|---|
| [room-session.ts](../../frontend/src/shared/realtime/room-session.ts) | 页面级**唯一** WS 连接。封装 `connectRoom`，把快照、事件批次、RTC 信令、关闭码分发给多个订阅者；后订阅者收到当前快照重放。 |
| [room-connection.ts](../../frontend/src/shared/realtime/room-connection.ts) | 恢复策略按计划书 5.6：首次进入读快照安装 `throughSeq`；断线重连按已保存游标补齐，不重复拉快照；仅 `CURSOR_EXPIRED`/`CURSOR_AHEAD`/`sync.required`/`4408` 时退回重装快照。 |
| [server-clock.ts](../../frontend/src/shared/api/server-clock.ts) | 用响应信封的 `serverTime` 建锚点，之后用 `performance.now()` 单调推进。改系统时间、页面切后台都不影响倒计时。`client.ts` 在每个成功响应上调用一次。 |
| [StudentRoomPage.vue](../../frontend/src/features/student/StudentRoomPage.vue) | 学生课堂页：连接状态、当前题目、选项、倒计时、提交、去回放、离开。 |
| [RoundCard.vue](../../frontend/src/features/student/components/RoundCard.vue) | 题干与选项渲染，单选/多选/判断；公布后标出正确选项与解释；键盘可达（`fieldset` + 原生 radio/checkbox），提交失败时焦点移到错误提示。 |
| [round-state.ts](../../frontend/src/features/student/state/round-state.ts) | 客户端事件→状态函数，与后端 `RoomStateApplier` 语义一致。 |
| [answer-submit.ts](../../frontend/src/features/student/state/answer-submit.ts) | 四态提交状态机、错误分类、0.5/1/2/4/5 秒退避、重试前核对。 |
| [ReplayPage.vue](../../frontend/src/features/replay/ReplayPage.vue) + [replay-state.ts](../../frontend/src/features/replay/replay-state.ts) | 学生端回放：按 G 的四步顺序接入，可拖动定位并重建当时的题目、作答、举手队列、当前互动与课堂文字。 |

提交过程严格区分「待提交 / 正在确认 / 已提交 / 本轮已截止」：**只有拿到 201 或 200 回执才算已提交**，请求发出、超时、断网都不算。

## 与各成员的接入点

| 对接成员 | 使用的入口 | 需要保持的约定 |
|---|---|---|
| A | API-22 快照、API-18 加入、API-20 离开 | 快照的 `activeRound` / `myAnswer` 结构；`throughSeq` 作为订阅起点 |
| B | API-25 个人轮次视图、API-29 提交、API-30 查询本人作答 | **这三个接口目前尚未实现**，前端已按 `docs/spec/openapi.json` 实现并在单测中固定行为。B 落地时保持 `selectedOptionIds` 与 `Answer` 回执字段不变即可直接联调 |
| C | `/ws/v1` 协议、API-41 事件分页 | 收批次→应用完→再 `ack`；`scannedThroughSeq` 推进游标；`4401/4403/4408` 的处理沿用 `room-connection.ts` |
| D | `InteractionPanel` | 新增可选 `session` 属性：传入时使用页面连接，不传时保持自建连接（教师端行为不变） |
| E | 教师工作台 | 无直接耦合；`RoomCard` 可复用于教师预览 |
| G | API-42 打开回放、API-43 定位快照 | 严格四步：manifest 固定上界 → 快照 → 按 `scannedThroughSeq` 补齐 → 本地重放 |

## 关键实现约定

1. **一条连接**：`InteractionPanel` 原先自己 `connectRoom`，只处理举手/连麦事件，会把 `ROUND_*` 与 `ANSWER_ACCEPTED` 丢掉。现在页面创建会话、面板订阅，答题与互动共用同一把游标；`sync.required` 后整体重读快照，不会出现两套状态各自退避。
2. **选项顺序不可再排**：`Round.options` 已按该学生的冻结顺序返回，前端只负责按数组顺序渲染。代码中没有任何 `sort`/`shuffle`。
3. **截止与公布是部分合并**：`ROUND_CLOSED` / `ROUND_REVEALED` 的载荷只有 `roundId`、`version`、`solution`，不含选项。若整体替换轮次，学生会看到选项顺序跳变；因此只合并状态、版本与标准答案。
4. **幂等键作用域**：`${userId}:${roomId}:${roundId}:answer`，由 `beginOperation` 写入 sessionStorage。刷新、重连、超时重试都复用同一个键，服务端只会有一条答案。只有业务成功后才 `completeOperation`。
5. **重试前先核对**：任何网络类失败都先 `GET answers/me`，已有回执就直接进入「已提交」并停止重试。这就是「不让一次网络重试变成第二次作答」。
6. **恢复顺序**：换轮次时清空提交状态并回填本地草稿；重新连上后若尚无回执则核对一次。
7. **序号一律 BigInt**：`throughSeq`、`roomSeq`、`headSeq`、`firstSeq`、`snapshotSeq` 全部按十进制字符串比较。
8. **公布前不猜答案**：`solution` 为 `null` 时界面不显示任何正确性推断。
9. **恢复按游标补齐**：断线重连不再无条件重拉快照，只有本地游标不可用时才回到快照（计划书 5.6）。这样抖动重连的代价是补几条事件，而不是整份快照。
10. **回放与实时共用状态函数**：`applyRoundEvent` 同时服务实时课堂与回放，队列按 `queueSeq` 用 BigInt 排序（计划书 7.3）。
11. **键盘焦点**：加入课堂与提交答案失败时，焦点自动移到 `role="alert"` 的错误提示；输入框用 `aria-invalid` / `aria-describedby` 关联错误。

## 本地验证

在 `frontend` 目录执行：

```powershell
npm run api:check
npm run typecheck
npm test
npm run build
```

结果见 [F 模块验证记录](test-reports/f-member-verification.md)：契约检查通过、类型检查干净、**69 项前端测试全绿**、生产构建成功。

## 已知边界

1. **无法端到端验证答题链路**：开题（API-26）与作答（API-29/30/25）属于 B，后端尚未实现任何 Question/Round/Answer 控制器。前端行为目前在单元测试中固定；B 交付后需要补一次真实浏览器联调。
2. 回放页渲染题目、作答、举手队列、当前互动与课堂文字；不含音频与心跳（符合契约）。
3. 事件保留窗口清理尚未实现，因此 `CURSOR_EXPIRED` 目前只在快照缺失时出现；一旦 H 或 C 接入清理，客户端的「退回重装快照」分支才真正被触发。
