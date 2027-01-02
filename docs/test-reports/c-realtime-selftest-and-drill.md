# C 模块自测用例、预期事件序号与消息中断/跨节点演练步骤

对应 `2026-12-18` 联调清单的 **C1（P1 · 自测准备）** 与 **C2（P1 · 自测准备）**。本文给出可直接复跑的单元测试与真实 MySQL 8 集成测试、固定事件序号的预期输出，以及交给 **H** 用于跨节点切换（I10 / H5）与消息中断（I11 / H6）演练的标准化核对步骤。

## 一、一键复跑命令

### 1. C1 并发回归与核心单元测试（无需 Docker / MySQL）

```powershell
cd backend
.\mvnw.cmd -B -ntp test "-Dtest=RoomWakeupDispatcherTest,RoomWebSocketHandlerTest,MissingEventReconcilerTest,OutboxPublisherTest"
```

- 本机如为 JDK 21（`pom.xml` enforcer 目标 JDK 17），附加 `"-Denforcer.skip=true"`（仍按 `--release 17` 编译）。

### 2. C1 + C2 固定事件序号真实 MySQL 8 集成自测（含真实 A 快照与真实 B 统计）

```powershell
cd backend
.\mvnw.cmd -B -ntp -Pintegration verify "-Dit.test=RealtimeSelfTestIT,RealtimeMySqlIT"
```

- 本机无 Docker 时，按 [运行与验收](../testing.md) 设置 `CLASSROOM_TEST_DB_URL` / `CLASSROOM_TEST_DB_USER` / `CLASSROOM_TEST_DB_PASSWORD` 指向专用 `classroom_it` 库后执行。
- 固定序号测试类：`backend/src/test/java/edu/classroom/integration/RealtimeSelfTestIT.java`。

---

## 二、C1：可重复执行用例与预期事件序号

### 2.1 订阅并发窗口回归（不等事件 6 追齐到 5）

- 测试入口：
  - `RoomWakeupDispatcherTest.aListenerRegisteredDuringInFlightWakeupCatchesUpWithoutFutureEvents`
  - `RoomWebSocketHandlerTest.reconnectingSubscriberDuringInFlightLastWakeupCatchesUpToSeqFiveAndKeepsOldConnectionHealthy`
- 固定并发顺序与预期结果：

| 步骤 | 课堂已提交序号 | 动作 | 预期结果 |
|---:|---:|---|---|
| 1 | 1～4 | 旧订阅消费并确认至 `4` | `activeRooms` 记录上界 `4` |
| 2 | 5 | 写入序号 `5`，启动线程分发 `5`，在旧监听者回调中用 `CountDownLatch` 暂停 | 旧回调阻塞期间房间锁已释放，不阻塞新连接注册 |
| 3 | 5 | 新连接携带 `afterSeq="4"` 发起 `subscribe` | `subscribed.headSeq="5"`；分发器基于 `max(observedSeq, maxInFlight)` 立即唤醒至 `5`，且注册后重读 `events.head` 双重兜底 |
| 4 | 5 | 放行旧回调并执行 `MissingEventReconciler.reconcileOnce()`（**不再产生事件 6**） | 新连接收到 `events.batch(fromSeq="4", throughSeq="5", events=[#5])`；旧连接正常收到 `#5` 并 `ack("5")` 成功 |

### 2.2 空可见批次、重复通知与 `4408` 快照重订（固定序号 1～40）

- 测试入口：`RealtimeSelfTestIT.c1FixedSequenceEmptyBatchDuplicateWakeupAnd4408SnapshotRecovery`
- 参与角色：1 名教师（`teacher`）、2 名学生（`student`、`otherStudent`），单选轮次 `r1`（正确答案 `["a"]`，冻结选项顺序 `["b","a"]`）。

| 序号区间 | 持久化事件 | 关键内容 | 预期观察结果 |
|---:|---|---|---|
| 1 | `ROOM_STARTED` | 课堂启动（版本 2） | 教师可见 `joinCode`；学生 `joinCode=null` |
| 2 | `ROUND_OPENED` | 发布轮次 `r1`，2 人获资格 | 教师见 `solution`；学生 `solution=null`，选项顺序 `b -> a` |
| 3 | `ANSWER_ACCEPTED` | `student` 选 `["a"]`（对） | 公布前学生 `answer.isCorrect=null` |
| 4 | `ANSWER_ACCEPTED` | `otherStudent` 选 `["b"]`（错） | **对 `student` 不可见** |
| 5 | `HAND_RAISED` | `otherStudent` 举手（`queueSeq=1`） | **对 `student` 不可见** |
| （校验 A） | `afterSeq="3"` 补齐至 `5` | `student` 走 WS `subscribe` 与 HTTP `API-41` | **空可见批次推进游标**：`events=[]`，WS `events.batch` 为 `fromSeq="3", throughSeq="5"` 并接受 `ack("5")`；`API-41` 返回 `scannedThroughSeq="5", hasMore=false` |
| （校验 B） | 重复唤醒 `3/4/5/5` | 教师已确认 `5` 后模拟 RabbitMQ 重投 | **重复通知不重复计数**：教师仍只有 1 个 `events.batch`（无重复事件）；触发真实 B `RoundStatisticsProviderAdapter` 推送 `stats.updated` 保持 `roundId=r1, throughSeq="5", submittedCount=2, correctCount=1` |
| 6～37 | `ROOM_UPDATED`（偶）/ `HAND_CANCELLED`（奇，他人私有） | 慢连接 `student`（起点 `afterSeq="5"`）累计 32 批不发 `ack` | 收到 32 批 `events.batch`，第 32 批 `throughSeq="37"`，尚未断连 |
| 38 | `ROOM_UPDATED` | 第 33 批未确认触发背压阈值（32 批上限） | 服务端下发 `sync.required(reason="BUFFER_OVERFLOW", snapshotUrl="/api/v1/rooms/<roomId>/snapshot")` 并以 **`4408`** 关闭连接 |
| （恢复） | 读取真实 `API-22` 快照 | `GET /api/v1/rooms/{roomId}/snapshot` | 返回 `throughSeq="38"`、`room.joinCode=null`、`activeRound.roundId=r1`、`activeRound.solution=null`、`myAnswer.isCorrect=null`；客户端新连 WS 发送 `subscribe(afterSeq="38")` 收到 `subscribed(headSeq="38")` |
| 39 | `ROUND_CLOSED` | 截止轮次 `r1` | 续订连接按增量收到 |
| 40 | `ROUND_REVEALED` | 公布轮次 `r1` 答案 `["a"]` | 续订连接仅收到 `events.batch(fromSeq="38", throughSeq="40", events=[#39, #40])`，零重复、零缺失，公布后可见 `solution.correctOptionIds=["a"]`，`ack("40")` 通过 |

---

## 三、C2：固定事件 `stats.updated` 合并推送核对（序号 1～7）

- 测试入口：`RealtimeSelfTestIT.c2CoalescedStatsUpdatedPushMatchesRoundAndThroughSeqAcrossMultipleAnswers`
- 参与角色：1 名教师同时开启 **2 个 WS 连接**（`teacherTabA`、`teacherTabB`）、3 名学生（`s1`、`s2`、`s3`），单选轮次 `r1`（选项 `a` 对、`b` 错）。
- 调用链路：真实 `RoomWebSocketHandler` 100ms 合并窗口 → 真实 B `RoundStatisticsProviderAdapter` → 真实 MySQL `StatisticsService`，并与真实 `API-31`（`GET /api/v1/rooms/{roomId}/rounds/{roundId}/statistics?minSeq=5`）逐字段比对。

| 合并窗口 | 事件序号 | 触发事件 | 定时器调度次数 | 教师两端 `stats.updated` 预期 | 学生端预期 |
|---|---|---|---:|---|---|
| 窗口 1（`T0+100ms`） | 1～2 | `#1 ROOM_STARTED`、`#2 ROUND_OPENED` | 1 | `roundId=r1`、`throughSeq="2"`、`eligibleCount=3`、`submittedCount=0`、`correctRate=null` | 0 条 |
| 窗口 2（同一 100ms 内突发 + 重复唤醒） | 3～5 | `#3 s1=a(对)`、`#4 s2=b(错)`、`#5 s3=a(对)` + 重复 `wakeup("5")` | **1**（合并为单次） | 两标签页各收 **1 条**：`roundId=r1`、`throughSeq="5"`、`eligibleCount=3`、`submittedCount=3`、`correctCount=2`、`unansweredCount=0`、`optionCounts=[a:2, b:1]`；与 `API-31?minSeq=5` 完全一致 | 0 条 |
| 窗口 3（下一 100ms） | 6～7 | `#6 ROUND_CLOSED`、`#7 ROUND_REVEALED` | 1 | `roundId=r1`、`throughSeq="7"`、`submittedCount=3`、`correctCount=2` | 0 条 |

---

## 四、交给 H 的操作步骤：消息中断（I11）与跨节点切换（I10）演练

以下步骤基于仓库当前 `compose.yml` + `compose.dev.yml`（`app-a` 业务 `18080` / 管理 `18091`，`app-b` 业务 `18082` / 管理 `18092`，`mysql` `3306`，`rabbitmq` `5672`），可直接配合 H 的 `tools/fault-drill.mjs`、`tools/metrics-snapshot.mjs` 与 `tools/reconcile.mjs` 执行。

### 4.1 如何查看待发送记录（3 种互补入口）

#### 入口 A：直接查 MySQL `outbox` 表（最权威，含租约与失败原因）

```powershell
# 查看当前未发布总数、按状态分布与最老待发年龄（秒）
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" classroom -e "
SELECT o.status, COUNT(*) AS cnt,
       MAX(o.attempts) AS max_attempts,
       ROUND(TIMESTAMPDIFF(MICROSECOND, MIN(e.occurred_at), CURRENT_TIMESTAMP(3)) / 1000000, 2) AS oldest_age_sec
FROM outbox o
JOIN room_event e ON e.event_id = o.event_id
WHERE o.status <> '\''PUBLISHED'\''
GROUP BY o.status;
"'

# 查看指定课堂（替换 <ROOM_ID>）未发布事件明细（含 room_seq、租约持有者与最近错误码）
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" classroom -e "
SELECT e.room_seq, e.event_type, o.status, o.attempts, o.lease_owner, o.lease_until, o.next_attempt_at, o.last_error_code
FROM outbox o
JOIN room_event e ON e.event_id = o.event_id
WHERE e.room_id = '\''<ROOM_ID>'\'' AND o.status <> '\''PUBLISHED'\''
ORDER BY e.room_seq ASC
LIMIT 20;
"'
```

#### 入口 B：抓取两实例 Prometheus 指标（不依赖数据库权限）

```powershell
# 一键抓取 app-a (18091) 与 app-b (18092) 业务指标并保存原始文本到 artifacts/metrics/
node tools/metrics-snapshot.mjs
```

重点核对以下 4 组 C 模块指标：
- `classroom_outbox_pending{instance_id="app-a|app-b"}`：当前 `PENDING + CLAIMED` 总数（故障期上升，恢复后必须归 `0`）；
- `classroom_outbox_oldest_age_seconds{instance_id="app-a|app-b"}`：最老未发布事件等待秒数（恢复后归 `0`）；
- `classroom_ws_connections{instance_id="app-a|app-b"}`：各节点当前活跃 WS 连接数（切节点后可观察迁移）；
- `classroom_event_replay_total{reason="http_catchup|ws_catchup"}`：HTTP `API-41` 与 WS 增量补齐累计次数。

#### 入口 C：通过教师观测看板 `API-46` 核对课堂视角

- 调用 `GET /api/v1/rooms/<ROOM_ID>/observability`，核对字段：
  - `pendingOutbox`（本课堂待发送条数）
  - `oldestPendingAgeMs`（本课堂最老待发毫秒数）
  - `lastCommittedSeq`（数据库 `classroom_writer.last_seq`）
  - `healthyAppInstances`（健康后端实例数）

---

### 4.2 消息中断与恢复演练步骤（供 H6 / T06 / I11）

1. **演练前基线**：确认双实例 `healthy`，运行 4.1 入口 A/B 确认 `outbox` 未发布为 `0`，记录当前课堂 `classroom_writer.last_seq = S0`。
2. **注入 RabbitMQ 中断**：
   - 方式 1（H 演练脚本）：`node tools/fault-drill.mjs --scenario broker`
   - 方式 2（手动精确控制窗口）：`docker compose pause rabbitmq`
3. **中断期间持续写入业务**：
   - 向 `app-a` 或 `app-b` 提交课堂变更/正式答案，将序号推进至 `S1`（`S1 > S0`）。
   - 核对：业务 HTTP 正常返回 `200/201`；双实例 `/actuator/health/readiness` 仍为 `healthy`（不因 RabbitMQ 中断被重启）。
4. **观察积压与 2 秒补偿行为**：
   - 运行 4.1 入口 A/B，确认 `outbox` 出现 `status IN ('PENDING','CLAIMED')`、`attempts >= 1`、`last_error_code`（如 `PUBLISH_ERROR` / `CONFIRM_TIMEOUT`），`classroom_outbox_pending > 0`、`classroom_outbox_oldest_age_seconds > 0`。
   - **说明**：对于本实例已有活跃 WS 订阅的课堂，`MissingEventReconciler` 按应用配置每 100 毫秒核对 `classroom_writer.last_seq` 并从 MySQL 补发事件，即使 RabbitMQ 暂停期间客户端也会被追齐至 `S1`；但 `outbox` 仍会忠实保留积压直到 RabbitMQ 确认接收。
5. **恢复 RabbitMQ 并等待退避重发**：
   - 执行 `docker compose unpause rabbitmq`。
   - `OutboxPublisher` 失败退避序列为 **`1, 2, 5, 10, 30` 秒**（单条记录退避上限 30 秒，租约 15 秒）；恢复后最多等待约 30 秒即可完成全部补发并标记 `PUBLISHED`。
6. **恢复后确认补齐（4 项全部满足即通过）**：
   - MySQL：`SELECT COUNT(*) FROM outbox WHERE status <> 'PUBLISHED'` 返回 **`0`**；
   - 指标：`node tools/metrics-snapshot.mjs` 显示两实例 `classroom_outbox_pending = 0`、`classroom_outbox_oldest_age_seconds = 0`；
   - 客户端补齐：在另一实例调用 `GET /api/v1/rooms/<ROOM_ID>/events?afterSeq=<S0>&untilSeq=<S1>`（`API-41`）或检查 WS 已确认游标，确认覆盖 `(S0, S1]` 且无缺口、无重复；
   - 全量对账：运行 `node tools/reconcile.mjs` 确认 C1～C7 全部通过。

---

### 4.3 跨节点切换与宕机恢复演练步骤（供 H5 / T04 / I10）

1. **故障前准备**：客户端通过 `app-a`（或经 Nginx 8443）建连订阅课堂，提交答案并保留成功回执（含 `answerId` 与 `roomSeq = S1`）。
2. **停掉 `app-a`**：
   - 执行 `powershell -File tools/fault-app.ps1 -Instance app-a -Action stop` 或 `node tools/fault-drill.mjs --scenario app-node --instance app-a`，记下故障发生时刻 `T_fault`。
3. **跨节点续接 `app-b`**：
   - 客户端在 `app-b` 使用原 `SID` 会话重连 `/ws/v1` 并发送 `subscribe(afterSeq=<客户端已确认序号>)`（如收到 `4408` 则先调 `API-22` 获取 `throughSeq` 再重订）。
   - 若 `app-a` 停机瞬间正持有某条 `outbox` 记录的 `CLAIMED` 租约，`app-b` 会在 `lease_until`（15 秒）到期后自动接管投递；同时 `app-b` 上的 `MissingEventReconciler` 按应用配置每 100 毫秒巡检 `classroom_writer.last_seq`，且 `subscribe` 注册后会立即重读已提交上界，客户端无需等待 15 秒租约即可直接从 MySQL 追平至最新序号。
4. **恢复计时与核对（目标 30 秒内）**：
   - 记录客户端在 `app-b` 收到 `subscribed` 并追平至 `classroom_writer.last_seq` 且页面状态一致的时刻 `T_recover`，确认 `T_recover - T_fault < 30s`；
   - 在 `app-b` 调用 `API-22`、`API-30`、`API-41` 核对原 `answerId` 存在、无重复事件、轮次与统计 `throughSeq >= S1`；
   - 重启 `app-a`（`powershell -File tools/fault-app.ps1 -Instance app-a -Action start`），待 `healthyAppInstances = 2` 后复查 `outbox` 未发布为 `0` 且 `node tools/reconcile.mjs` 通过。

---

## 五、保留窗口外旧游标恢复闭环与历史事件保留策略（已定版）

对应 [2026-12-30 功能联调记录](a-integration-2026-12-30.md#后续验收) 第 4 项。已完成保留窗口外旧游标恢复闭环的真实 MySQL 8 实测验证，并正式定版验收期历史事件保留策略与未来物理清理硬约束。

### 5.1 固定序号真实 MySQL 8 自测（序号 1～8）

- 测试入口：`RealtimeSelfTestIT.retentionWindowExpiredCursorTriggers4408AndRecoversViaSnapshotAndReplay`
- 复跑命令：`cd backend; .\mvnw.cmd -B -ntp -Pintegration verify "-Dit.test=RealtimeSelfTestIT"`

| 阶段 | 数据库状态 | 触发动作 | 预期结果 |
|---|---|---|---|
| 建基线 | 写入 `#1 ROOM_STARTED`、`#2/#3 ROOM_UPDATED`；生成 G 历史快照 `through_seq=3`；再写 `#4 ROUND_OPENED(r1)`、`#5 s1 作答`、`#6 s2 作答` | 保持一条已订阅于 `afterSeq="1"` 的滞后连接 `lagging` | `classroom_writer.last_seq=6`，快照 `3` 已落库，且当前轮次 `ROUND_OPENED(#4)` 留在保留窗口内 |
| 裁剪 `<= 3` | 删除 `room_seq <= 3` 的 `outbox` 与 `room_event`（`earliestAvailable=4`） | 唤醒滞后连接 `lagging`；另用新连接发 `subscribe(afterSeq="0")` 与 `"2"` | 滞后扫描与新订阅均下发 `sync.required(reason="CURSOR_EXPIRED", snapshotUrl="/api/v1/rooms/<roomId>/snapshot")` 并以 **`4408`** 关闭 |
| 实时恢复 | 同上（`earliestAvailable=4`, `last_seq=6`） | 客户端按 `snapshotUrl` 重读真实 `API-22` 快照（得 `throughSeq="6"`、`activeRound=r1`、`myAnswer.isCorrect=null`），新连 WS 发 `subscribe(afterSeq="6")`，再追加 `#7 ROUND_CLOSED`、`#8 ROUND_REVEALED` | 续订成功（`headSeq="6"`），后续收到 `fromSeq="6", throughSeq="8", events=[#7, #8]`，零重复零缺失，公布后可见标准答案 `["a"]`，`ack("8")` 通过 |
| 回放边界 | 同上（`earliestAvailable=4`, `last_seq=8`） | 依次查 `API-42`、`API-43(atSeq=2/3)`、`API-41(afterSeq=2/3)` | `API-42` 返回 `firstSeq="4", headSeq="8"`；`atSeq=2` 与 `afterSeq=2` 同步返回 **`410 CURSOR_EXPIRED`**；从边界快照 `3` 接 `API-41(afterSeq=3, untilSeq=8)` 正常补齐 `#4/#5/#7/#8` 至 `scannedThroughSeq="8"` |
| 全裁剪边界 | 先生成快照 `through_seq=8`，再删除全部 `room_event`（`earliestAvailable=null`, `last_seq=8`） | 分别用 `afterSeq="7"` 与 `afterSeq="8"` 查 `API-41` 和 WS `subscribe` | `afterSeq="7"` 触发 `410` / WS `4408`；`afterSeq="8"` 返回空页（`scannedThroughSeq="8", hasMore=false`）且 WS 正常订阅不报错 |

### 5.2 历史事件保留与未来物理清理策略（2026-12-30 定版）

1. **课程验收与演示期关闭自动物理删除**：遵循项目计划书默认 90 天保留口径，当前版本保持不启用自动物理清理定时任务、不新增数据库迁移，完整保留课堂 `room_event`，确保 H 整体验收与压测基线稳定。
2. **先快照、后清理的硬前置**：未来若需对历史事件执行物理清理（删除 `room_seq <= K` 的 `room_event` 及关联 `outbox`），必须先确认对应 `outbox.status = 'PUBLISHED'` 且已存在覆盖边界的 `room_snapshot(through_seq = K)`；绝不删除 `classroom_writer` 协调行。
3. **保留活跃轮次 `ROUND_OPENED` 锚点**：`V102` 为 `RoundViews.latestPublishedId` 建立了 `room_event(room_id, event_type, room_seq)` 索引（供 `API-22` 实时快照和 `stats.updated` 推送定位最新已发布轮次）；实测证实越界删除最新轮次的 `ROUND_OPENED` 行会导致 `API-22` 返回 `activeRound=null` 与 `myAnswer=null`。因此活跃课堂的清理上界 `K` 必须严格小于最新一条 `ROUND_OPENED` 的 `room_seq`，或仅对已结课课堂执行清理。
4. **统一过期判定与实时恢复**：保留窗口下界为 `earliest = MIN(room_seq)`（若 `room_event` 全部清理且 `last_seq > 0`，C 侧按 `last_seq + 1` 判定）。C 的 `API-41` 与 WS `/ws/v1` 对 `afterSeq < earliest - 1` 统一返回过期（HTTP `410` / WS `4408 CURSOR_EXPIRED`），由客户端按 `snapshotUrl` 重读 `API-22` 实时快照后以 `throughSeq` 续订。
5. **未来启用激进清理的跨模块升级前提**：当前未启用物理清理，回放端点 `API-42`/`API-43`（含 `atSeq=0`）无边界冲突。若后续版本确需支持越过活跃轮次或清空全部 `room_event` 的物理清理，须同步完成两项跨模块升级再开启：（a）在 `question_round` 或 `RoundViews` 中增加不依赖 `room_event` 的轮次定位兜底；（b）将 `ReplayService` 的 `atSeq=0` 过期判定与空表 `firstSeq` 收敛到有效快照基线 `K`。

### 5.3 12 月 31 日跨模块复测

第 5.2 节第 3、5 项所列问题已修复。测试库先保存序号 8 的快照，再移除这间课堂的全部事件。API-22 仍能还原当前题、本人答案和教师统计，推送查询也取到同一轮的 2 份作答。API-42 返回 `firstSeq = headSeq = 8`，API-43 可定位到 8，对 0、3、7 均返回 410。用例见 `RealtimeSelfTestIT`。

演示和验收期间继续保留完整历史。上述删除操作只在独立测试库内模拟，应用没有启用自动清理。
