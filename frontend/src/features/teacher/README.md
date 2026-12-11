# teacher

E：教师题库、课堂控制、统计、互动、诊断和看板。

业务类型从 `shared/api/generated.ts` 导入，请求统一通过 `shared/api/client.ts`；不要另建 API 前缀或用假数据替代联调完成状态。

## 目录

```
features/teacher/
  api/errors.ts       失败文案、requestId 提示、重试策略、版本冲突与会话失效判断
  api/idempotency.ts  逻辑操作的幂等键（sessionStorage + 内容指纹）
  api/versioning.ts   带 expectedVersion 的写操作：冲突时重读并交教师确认
  api/requests.ts     教师端全部 HTTP 端点与契约路径清单
  state/rooms.ts      我的课堂列表（分页、去重、建课）
  state/room-console.ts 单个课堂控制台：课堂、快照序号、成员、生命周期动作
  state/labels.ts     状态与时间格式化
  components/         建课表单、课堂信息表单、成员列表
  TeacherHome.vue     教师工作台：课堂列表与建课
  RoomConsolePage.vue 课堂控制台：开始/结束、改信息、成员与在线采样
```

## 约定

1. **所有请求走 `api/requests.ts`**。页面不得直接拼 `/api/v1` 路径，也不得自行调用 `fetch`；新增端点先补 `requests.ts` 与 `CONTRACT_ENDPOINTS`，契约测试会对照 `docs/spec/openapi.json` 检查路径和方法。
2. **写操作必须有幂等键**。`beginOperation(scope, body)` 按规范化内容复用未完成的键，业务成功（含重放）后调用 `completeOperation`。网络超时、502/503/504、429 才能用原键重试；500 结果不确定，先查询再决定。
3. **状态写操作带 `expectedVersion`**。使用 `runVersionedWrite`：遇 `VERSION_CONFLICT` 时重读对象并让教师确认，不自动重试，也不把版本号加一。
4. **序号一律按字符串传递**，比较时转 `BigInt`；不要把 `roomSeq`、`throughSeq`、`headSeq` 当 `Number`。
5. **恢复顺序固定**：先读 `GET /rooms/{roomId}/snapshot` 安装 `throughSeq`，再从该序号订阅事件；空可见批次也要按 `scannedThroughSeq` 推进。
6. **空值语义**：空分母的比率与无样本指标显示 `—` 或"尚无样本"，不显示 0。

## 当前进度

已接入 A 的课堂与成员接口（API-12～22）：课堂列表与建课；控制台读取课堂与一致性快照、安装 `throughSeq`；课堂信息修改、开始/结束课堂（均带 `expectedVersion`）；成员分页、在线采样与移出。

课堂控制台使用师生共用的互动面板处理举手队列、点名、语音和文字。题库、轮次、统计、诊断、看板和回放随 B/G/H 的接口接入。验证记录见 [docs/test-reports/e-member-step2.md](../../../../docs/test-reports/e-member-step2.md)。

## 检查

在 `frontend` 目录运行 `npm run typecheck`、`npm test`、`npm run build`。
