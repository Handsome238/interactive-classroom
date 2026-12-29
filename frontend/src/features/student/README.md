# student

F：学生加入课堂、答题、待确认恢复与互动。

业务类型从 `shared/api/generated.ts` 导入，请求统一通过 `shared/api/client.ts`；不要另建 API 前缀或用假数据替代联调完成状态。

## 结构

| 文件 | 职责 |
|---|---|
| `StudentHome.vue` | 用 6 位加入码加入课堂，分页查看历史回放。幂等键走 `features/teacher/api/idempotency.ts` |
| `StudentRoomPage.vue` | 课堂页：创建唯一实时会话、渲染当前轮次、提交作答、断线状态 |
| `components/RoundCard.vue` | 题干与选项展示；公布后标出正确答案 |
| `state/round-state.ts` | 事件 → 轮次状态；与后端 `RoomStateApplier` 语义一致 |
| `state/answer-submit.ts` | 提交状态机、错误分类、退避重试与核对 |

## 不能踩的线

1. `options` 已按本人冻结顺序返回，**不要再排序或打乱**。
2. `ROUND_CLOSED` / `ROUND_REVEALED` 不含选项，只能部分合并；整体替换会让选项顺序跳变。
3. 四态里只有拿到 201/200 回执才算「已提交」；请求发出不算。
4. 网络失败后先调 `answers/me` 核对，确认没有回执再用**同一个幂等键**重发。
5. 序号全部按十进制字符串用 `BigInt` 比较。
6. 公布前 `solution` 为 `null`，不要用本地推断补正确选项。
7. 断线重连由 `shared/realtime/room-connection.ts` 按游标补齐，页面不要自己再拉一次快照。
8. 加入与提交的错误提示都带 `tabindex="-1"` 并在出现时获得焦点，改错误文案时别把 `ref` 弄丢。
9. 每次提交固定用户、课堂、轮次、选项和请求键。换题、切换用户或离开时中止旧任务。收到 `429` 时至少等待 `Retry-After` 指定的秒数。
