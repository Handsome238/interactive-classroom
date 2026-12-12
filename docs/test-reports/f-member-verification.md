# F 模块验证记录

日期：2026-12-12。分支 `feature/f-student-room`，基线 `835580c`（D 的连麦提交）。

## 环境

- Node.js 24.20.0、npm 11.19.0（`package.json` 要求 `>=24.13.0 <25`）
- Windows 11，PowerShell 7
- 依赖通过 `npm install` 安装，未修改 `package-lock.json`

## 命令与结果

在 `frontend` 目录执行：

| 命令 | 结果 |
|---|---|
| `node ../tools/check-contract.mjs` | PASS：47 个 HTTP 接口，引用、写入约定、负责人和交接表一致 |
| `npm run api:check` | 通过，输出「接口契约与前端类型一致」 |
| `npm run typecheck` | 通过，`vue-tsc -b` 无输出 |
| `npm test` | **16 个测试文件、73 项测试全部通过** |
| `npm run build` | 通过，产物 `dist/assets/index-*.js` 159.88 kB（gzip 58.77 kB） |

## 测试清单

| 文件 | 项数 | 覆盖点 |
|---|---|---|
| `shared/realtime/room-session.test.ts` | 3 | 快照与事件分发、后订阅者重放、退订、`4403`/`4401` 通知 |
| `shared/realtime/room-connection.test.ts` | 3 | 重连按游标补齐且不重复拉快照；`CURSOR_EXPIRED` 退回快照；`sync.required` 重装快照 |
| `shared/api/server-clock.test.ts` | 3 | 无锚点回退、单调推进、非法时间不产生 NaN |
| `features/student/state/round-state.test.ts` | 7 | 开题换轮、截止与公布的部分合并、选项顺序保持、只记本人作答、无关事件不重渲染 |
| `features/student/state/answer-submit.test.ts` | 9 | 成功、已截止不重试、网络失败先核对、同键退避重试、重复提交取回原回执、资格与选项错误、空选择、退避序列、5xx 可重试 |
| `features/replay/replay-state.test.ts` | 7 | 快照起步、轮次累积、部分合并、只记本人作答、标题与文字去重、举手队列 BigInt 排序与取消、邀请后离队与互动结束 |
| 其余（既有 A/C/D/E 相关） | 41 | 未改动，全部通过 |

相对基线 42 项的净增 31 项，全部来自 F 新增模块。

## 对照计划书补充的三项（本轮）

| 计划书条款 | 原缺口 | 处理 | 验证 |
|---|---|---|---|
| 5.6「恢复时按保存的游标补齐；游标早于保留窗口则重新读取快照」 | 原实现每次重连都无条件重读快照 | 保留游标，仅在 `CURSOR_EXPIRED`/`CURSOR_AHEAD`/`sync.required`/`4408`/批次区间不符时重装快照 | `room-connection.test.ts` 第 1–3 项 |
| 7.3「以事件驱动同样的题目、队列和作答展示」 | 回放只重建题目与作答 | `replay-state` 增加举手与通话状态；页面展示队列与当前互动 | `replay-state.test.ts` 第 6–7 项 |
| 7.2「表单具备键盘焦点和明确的错误位置」 | 只有 `role="alert"`，无焦点管理 | 加入课堂与提交失败时焦点移到错误提示；`aria-invalid` / `aria-describedby` 关联 | 类型检查与构建；浏览器侧需实测确认 |

## 未覆盖的部分

**答题链路没有端到端验证。** 原因不在前端：API-25、API-29、API-30 属于 B，后端没有任何 Question/Round/Answer 控制器，无法创建轮次或提交答案，因此浏览器里无法产生一道真实的题目。

前端行为按 `docs/spec/openapi.json` 固定：请求体 `{ selectedOptionIds }`、回执 `Answer`、错误码 `ROUND_CLOSED` / `NOT_ELIGIBLE` / `OPTION_INVALID` / `ANSWER_ALREADY_SUBMITTED` / `IDEMPOTENCY_CONFLICT` 均来自契约的 `x-error-codes`。

B 交付后需要补充的联调项：

1. 教师开题后学生端出现题目，选项顺序与 `round_eligibility.option_order` 一致。
2. 提交后刷新页面，状态仍为「已提交」且数据库只有一条答案。
3. 提交瞬间断网，重连后不产生第二条答案。
4. 截止后再提交返回 `ROUND_CLOSED`，界面转为「本轮已截止」。
5. 截止与公布事件的载荷只有 `roundId`/`version`/`solution`，界面选项顺序不跳变。
6. 断网期间产生的事件在重连后按游标补齐，页面不重新加载。

## 回放

回放接入的是 G 已实现的 API-42/43，理论上可端到端验证；但仓库内没有可直接运行的演示数据（需要 MySQL + 双实例），本轮只验证到类型、重放逻辑与构建。`ReplayPage` 的分页循环对 `scannedThroughSeq` 不前进的情况有显式终止条件，避免空批次造成死循环。
