# replay

G 与 E/F：历史状态重放、权限裁剪和播放控件。

业务类型从 `shared/api/generated.ts` 导入，请求统一通过 `shared/api/client.ts`；不要另建 API 前缀或用假数据替代联调完成状态。

## 接入顺序（不可自行调整）

1. `GET /api/v1/rooms/{roomId}/replay` → 固定本次会话的 `headSeq`。
2. `GET /api/v1/rooms/{roomId}/replay/snapshot?atSeq=<目标>` → 返回**快照本身**（`snapshotSeq` + `snapshot`），不是推进到 `atSeq` 的完整状态。
3. `GET /api/v1/rooms/{roomId}/events?afterSeq=<snapshotSeq>&untilSeq=<目标>&limit=200`，循环到 `hasMore=false`，用 `scannedThroughSeq` 推进游标。
4. 按 `roomSeq` 顺序把事件应用在快照上。

## 当前实现

- `ReplayPage.vue`：拖动定位，0–1000 刻度映射到 `firstSeq..headSeq`，避免把大序号塞进 `Number`。
- `replay-state.ts`：快照 + 事件重放，输出课堂标题、轮次列表、本人作答、举手队列、当前互动与课堂文字。
- 选项顺序沿用开题时按本人排列的顺序；公布状态跟随历史时刻。
- 举手队列按 `queueSeq` 用 BigInt 排序；被邀请的举手立即离开等待队列（`CALL_CHANGED` 会让它变 `SELECTED`）。

## 边界

- 学生端不需要新接口，也不需要服务端返回「已推进到 atSeq」的全量状态。
- 回放不含音频与心跳；媒体协商帧不作为事件回放。
