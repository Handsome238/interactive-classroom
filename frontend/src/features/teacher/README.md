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

教师工作台按页面实例隔离课堂列表。控制台通过共享连接安装快照，成员全部取回后按 20 人分屏，点名使用完整名单。

- 在「知识点与题库」添加知识点、创建或修订题目、归档和选题。选题后设置时长、选项顺序与原轮次，再创建轮次。
- 在「轮次与统计」发布、提前截止、公布，查看选项分布和作答明细。统计以 throughSeq 去重，推送不足时通过 minSeq 补读。
- 在「诊断与二测」预览推荐题，选择同知识点已公布的原轮次。二测公布后在轮次页查看共同作答样本比较。
- 「监控看板」手动刷新，API-47 上报抽样的作答、举手和恢复耗时。课堂回放复用共用播放器，教师可查看历史作答人数。

题库与轮次接口已接入。逆序发布时，旧题统计推送由教师端过滤，缺失数据通过 API-31 补读。见 [E1/E2 验收及给 H 的绘制消息样例](../../../../docs/e-member-handoff.md)。

## 检查

在 `frontend` 目录运行 `npm run typecheck`、`npm test`、`npm run build`。
