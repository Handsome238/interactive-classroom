# 回放样例（固定数据）

按 2026-12-14 联调清单中 G 的 P1“给 E、F 一份可复查的回放样例”、以及 2026-12-18 清单 G1（师生回放对照）/G2（二测配对与诊断边界），本样例给出：

- 一组带序号的事件，覆盖开题、提交、举手、点名、文字、公布前、公布后；
- 每个检查点分别用“从序号 0 重放”和“从最近快照补齐”两条路径重建，结果一致；
- 一组可手算的二次测验配对数据；
- 真实接口（B 题库/轮次/作答、D 举手/点名/文字）跑通后的同一组预期值。

样例的主体由测试夹具按契约写真实表、并用公共 `EventAppender` 追加真实事件生成；B/D 已接通后，另用真实 HTTP 接口走了一遍完整课堂（见“真实课堂复验”）。

## 复现方式

```powershell
cd backend
.\mvnw.cmd -B -ntp -Pintegration verify -Dit.test=ReplaySampleIT
```

- 本机没有 Docker 时，按 [运行与验收](../testing.md) 配置 `CLASSROOM_TEST_DB_URL` 指向专用 `classroom_it` 库再执行。
- 测试类：`backend/src/test/java/edu/classroom/integration/ReplaySampleIT.java`。

## 课堂与事件序号

1 名教师、3 名学生（s1、s2、s3）；`start` 后课堂为 RUNNING（序号 1）。

| 序号 | 事件 | 关键内容 |
|---:|---|---|
| 1 | `ROOM_STARTED` | 课堂开始，版本 2 |
| 2 | `ROUND_OPENED` | 轮次 r1 OPEN，3 人获得作答资格 |
| 3 | `ANSWER_ACCEPTED` | s1 选 a（正确），等待公布前 `isCorrect=null` |
| 4 | `ANSWER_ACCEPTED` | s2 选 b（错误） |
| 5 | `HAND_RAISED` | s3 举手，`queueSeq=5`；此时生成快照 5 |
| 6 | `CALL_CHANGED` | 教师点名 s3，通话 INVITED，关联举手 s3 离开等待队列 |
| 7 | `CALL_CHANGED` | s3 接受，通话 CONNECTING |
| 8 | `CALL_TEXT` | 教师发“请说说你的思路” |
| 9 | `ROUND_CLOSED` | 截止，尚未公布 |
| 10 | `ROUND_REVEALED` | 公布答案；此时生成快照 10 |

## 检查点与预期

对每个检查点，测试同时用两条路径重建并比较全部 JSON（去掉 `generatedAt`）：

- 从序号 0 重放：`RoomStateService.replayFromInitial(roomId, seq)`；
- 从最近快照补齐：`RoomStateService.stateAt(roomId, seq)`（序号 2/4/5 用快照 0；6/8/9 用快照 5；10 用快照 10）。

教师和学生 s1 两个视角分别比较，结果必须逐字段相等。

| 检查点 | 教师应看到 | 学生 s1 应看到 |
|---|---|---|
| #2 开题 | 轮次 OPEN，提交 0，队列空 | 题目与选项（按个人顺序），无答案 |
| #4 提交后 | 提交 2，正确 1，选项 a=1、b=1 | `solution=null`，本人 `isCorrect=null` |
| #5 举手 | 队列中有 s3（WAITING） | 只看到自己的队列项（空） |
| #6 点名 | 队列清空，`activeCall=INVITED`，`handId` 指向 s3 的举手 | 通话与队列只给参与者/本人，其余为空 |
| #8 文字 | 最近消息 1 条：“请说说你的思路” | 非通话方看不到文字 |
| #9 公布前 | 轮次 CLOSED，可见标准答案与统计 | `solution=null`，本人 `isCorrect=null` |
| #10 公布后 | 轮次 REVEALED，统计与实时 API-22 一致 | 可见正确答案，`myAnswer.isCorrect=true` |

公布后的教师与学生投影还会与 `RoomSnapshotService.read` 的当前视图逐字段比对（去掉生成时间），确认回放重建与实时快照同源。

E/F 的页面对齐建议：在回放页定位到 **5**（看队列）、**6**（点名后队列变化）、**8**（文字）、**9**（公布前看不到答案）、**10**（公布后可见）即可，其余序号按同样方式展示。

## 可手算的二次测验数据

同一知识点两道不同题，原轮次已公布后再建二测；只有两轮都作答的学生参与配对：

| 学生 | 原题作答 | 原题正确 | 二测作答 | 二测正确 | 是否配对 |
|---|---|---|---|---|---:|
| s1 | a | ✅ | a | ✅ | 是 |
| s2 | a | ✅ | a | ✅ | 是 |
| s3 | b | ❌ | a | ✅ | 是 |
| s4 | 未作答 | — | b | ❌ | 否 |

- 配对人数：**3**（s1、s2、s3；s4 只答二测，不进入配对）。
- 原题正确率：2 / 3 ≈ 66.7%；二测正确率：3 / 3 = 100%。
- 变化：**+33.3 个百分点**。
- 接口实测：`matchedCount=3`、`beforeRate≈0.6667`、`afterRate=1.0`、`changePercentagePoints=33.3`，解释文本包含“3名学生两次均作答”。

对应测试：`ReplaySampleIT.retestPairingIsHandCheckable`；诊断与普通二测用例见 `DiagnosticsIT`、`RetestComparisonIT`。

## 真实课堂复验（B/D 已接通）

2026-12-18 清单 G1/G2 的自测另用真实 HTTP 走了一遍完整课堂，对应测试 `backend/src/test/java/edu/classroom/integration/ReplayRealClassroomIT.java`：

- 知识点用 G 的 API-06；题目、轮次、作答用 B 的 API-08/23/26/29/27/28；举手、点名、接受、文字用 D 的 API-33/36/38/40。
- 开题时 5 名学生，开题后第 6 人通过 API-18 加入。
- 原轮次 5 人作答、3 人正确（60%）；二测用同知识点新题，6 人作答，原 5 人中 4 人正确、第 6 人正确（5/6）。
- 检查点沿用固定样例的七类；分别从序号 0 与最近快照补齐，教师、s1、s4 三个视角逐字段一致；公布前学生看不到标准答案。
- API-45 预期：`matchedCount=5`、`beforeRate=0.6`、`afterRate=0.8`、`changePercentagePoints=20`。共同作答名单为 s1～s5；s6 只有二测答案，不进入配对。
- API-44 预期：`roundCount=2`、`responseCount=11`、`correctCount=8`、`correctRate≈0.7273`、`participantCount=6`、`status=CONSOLIDATE`。
- 已用真实 HTTP 跑通；B 的 `tools/smoke-answers.mjs` 也按同一组数字（配对 5 人、60%→80%、诊断 11/8）在真实课堂核对通过。

## 清单项对应

| 清单 | 交付/证据 |
|---|---|
| G1 师生回放对照 | 本文“课堂与事件序号”“检查点与预期”两张表；`ReplaySampleIT`（固定样例）；`ReplayRealClassroomIT`（真实接口） |
| G2 诊断边界 | `DiagnosisRulesTest` 保留 0/4/5 份与 59/60/79/80%；`DiagnosticsIT` 验证未作答不算错、空分母返回 `null` 与 `INSUFFICIENT`；本文手算表与 `RetestComparisonIT`/`ReplayRealClassroomIT` 给出共同作答名单、正确率和百分点 |

## 边界

- 样例验证的是 G 的读取/重放侧；B 接通后用真实 `POST /rounds`、`POST /rounds/{id}/open`、`POST /answers` 产生的事件必须保持相同字段（见 [G 成员交接说明](../g-member-handoff.md) 的接入点表），才能通过同一核对。
- 样例不覆盖媒体、心跳和临时统计推送（契约本就不进入回放）。
