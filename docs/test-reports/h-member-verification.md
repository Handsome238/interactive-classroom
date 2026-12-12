# H 模块验证记录（2026-12-13）

本次验证对应 `edu.classroom.observability` 的 API-46/47、4 个 Prometheus 指标、故障演练矩阵与基础负载驱动。环境为 Windows 10 + Docker Desktop（WSL2 后端，8 逻辑 CPU / 5.8 GiB），Nginx 8443 + app-a/app-b + MySQL 8.4 + Redis 7.4 + RabbitMQ 4，代码为本地工作区构建。

## 1. 接口与指标（通过）

| 项 | 结果 |
|---|---|
| `GET /api/v1/rooms/{id}/observability` | 200；初始 `sampleCount=0` 且 `p99Ms=null`；健康实例数 2 |
| `POST /api/v1/rooms/{id}/telemetry`（ANSWER_RENDER 185ms） | 200；同键重放返回 `X-Idempotent-Replay: true` 且**不重复计数** |
| 上报后看板 | `answer=1 条/185.0ms`、`hand=1 条/90.5ms`、`recovery=0 条/null` |
| 跨实例一致性 | 连续 3 次查询（被 Nginx 分发到不同实例）均为 `1 条/185.0ms` |
| 看板限流 | 连续两次轮询第二次返回 429、`Retry-After: 1` |
| `classroom_idempotent_replays_total` | `{operation="POST /api/v1/rooms/{id}/telemetry"} 1`，标签已去掉 UUID |
| `classroom_answer_to_render_seconds_count` | `{clock_mode="SAME_CLOCK",scenario="client"} 1` |
| 后端全量单测 | `mvn verify` **182 项通过** |

## 2. 故障演练矩阵（通过）

`node tools/fault-drill.mjs --scenario all` 一次跑完四类故障：

| 场景 | 结果 |
|---|---|
| `app-node` | app-a 停止后 app-b 全程 healthy；重启后 **11.97 s** 恢复 |
| `broker` | 暂停 RabbitMQ **32 s**，两个实例保持 healthy（未误判死亡） |
| `redis` | `FLUSHDB` 后键数 3→0，两实例 healthy，心跳键 **5 s 内**重建为 3 |
| `network` | 断开 app-a 后 **179 s** 转 unhealthy（12 次健康检查失败才翻转），app-b 全程 healthy；重连 **9.84 s** 恢复 |

证据：`artifacts/faults/*.json`。

## 3. 基础负载（通过，过程中修复一处网关死锁）

### 3.1 最终结果

`node tools/load-driver.mjs --students 200 --hold 6 --concurrency 50`，连续两轮：

| 轮次 | 加入 | 断线 | 登录 P50 / P99 | 加入 P50 / P99 | WS 建连 P50 / P99 |
|---|---|---|---|---|---|
| 第 1 轮 | 200/200 | **0** | 1261.1 / 2645.2 ms | 845.4 / 1204.2 ms | 71.8 / 233.2 ms |
| 第 2 轮 | 200/200 | **0** | 1380.8 / 2997.4 ms | 585.0 / 1153.2 ms | 89.7 / 261.3 ms |

两轮之间、之后各插入一次 5 人小负载：均 5/5 成功、0 断线。200 人那两轮分别收到服务端帧 9468 / 9330，`pong` 均为 400（200 连接 × 2 轮心跳）。

登录耗时 P50 在 1.2~1.4 秒，主要是 BCrypt(12) 的固有成本（单次约 250~400 ms）与 50 并发的排队，不是分布式链路问题。

### 3.2 发现的缺陷：网关在满负载后死锁（已修复）

**现象**：跑完一轮 200 人后，再连 5 人 → 5/5 在订阅后被服务端关闭（1013 `OVERLOADED`），`pong` 为 0；重启实例才恢复。

**线程栈证据**（`SIGQUIT` 导出，app-a 与 app-b 相同）：

```
"gateway-1" ... java.lang.Thread.State: WAITING (parking)
  - parking to wait for <0x...3b10> (a java.util.concurrent.locks.ReentrantLock$FairSync)
  at java.util.concurrent.locks.ReentrantLock.lock(...)
  at edu.classroom.realtime.api.RoomWebSocketHandler.lambda$execute$11(RoomWebSocketHandler.java:396)

... 同时另有线程：
java.lang.Thread.State: BLOCKED (on object monitor)
  - waiting to lock <0x...2800> (a edu.classroom.realtime.application.RoomWakeupDispatcher$RoomSubscriptions)
```

四个 `gateway-N` 线程（`gatewayExecutor` 全部线程）停在 `connection.lock.lock()`；另有线程阻塞在 `RoomSubscriptions` 监视器上。

**根因（锁顺序反转）**：`RoomWakeupDispatcher.wakeup` 在 `synchronized (subscriptions)` 内逐个调用监听者回调；回调链进入 `RoomWebSocketHandler.enqueueBatches` → `executor.execute`，执行器拒绝时走 `close(connection, 1013, ...)`，该路径需要 `connection.lock`。另一侧持有 `connection.lock` 的网关任务在关闭/注销路径上又需要 `RoomSubscriptions` 监视器。两者互相等待，4 个执行器线程全部停摆，队列再也排不空，之后每个新连接都被拒绝。

**修复**（`RoomWakeupDispatcher`，最小改动）：

1. `wakeup` 在监视器内只拷贝监听者列表，**释放锁后再回调**；回调失败时不推进 `observedSeq`，成功后在锁内推进。
2. `register` 同理：锁内只读 `observedSeq`，回调放到锁外执行，失败时注销注册。

**回归测试**（`RoomWakeupDispatcherTest`，4 项）：用一个阻塞的监听者复现「回调进行中」，断言此时注册新监听者不会被监视器阻塞（无修复时该断言必然超时失败）；另覆盖上界推进、失败不推进、新监听者收到已观察上界。

**修复前后对照**：

| 步骤 | 修复前 | 修复后 |
|---|---|---|
| 重启后 5 人 | 5/5，0 断线 | 5/5，0 断线 |
| 接着 200 人 | 200/200 | 200/200，0 断线 |
| **紧接着再 5 人** | **5/5 被 1013 关闭** | **5/5，0 断线** |
| 再一轮 200 + 5 人 | — | 均 0 断线 |

### 3.3 负载驱动自身的问题（已修正）

第一版驱动订阅后**从不发送 `ack`**，服务端按协议在累计 32 个未确认批次后以 `4408 BUFFER_OVERFLOW` 关闭连接（200 人时出现 22 条 / 7 条断线）。这不是服务端缺陷：接口文档 5.4 要求客户端完整处理一个批次后 `ack` 并推进游标。驱动补上逐批 `ack` 后断线归零。

## 4. 事实对账（通过）

`node tools/reconcile.mjs --room <200 人的课堂>`：

| 编号 | 检查 | 结果 |
|---|---|---|
| C1 | `writer.last_seq` = 快照 `throughSeq` = `MAX(room_seq)` | 200 / 200 / 200 |
| C2 | 事件序号单调、无重复、扫描到上界 | 200 条，`scannedThroughSeq=200` |
| C3 | API 事件数 = 数据库 `room_event` 条数 | db=200，api=200 |
| C4 | 本课堂 outbox 未发布记录 | 0 |
| C5 | `/replay` 的 `headSeq` = 实时快照 `throughSeq` | 200 = 200 |
| C6 | 学生视角不含他人私有事件且游标到上界 | 可见 1/200，`scannedThroughSeq=200` |
| C7 | 成功回执 = 数据库答案集合 | SKIP（答题链路未实现） |

C6 是权限过滤的关键性质：学生只看到自己那 1 条 `MEMBER_JOINED`，但游标仍推进到 200，说明「按权限过滤不改变扫描区间」——接口文档 5.4 的这条约定成立，客户端不会因为看不到别人的事件而卡在空批次上反复请求。

另一个 5 条事件的小课堂同样 6 项全过。证据：`artifacts/reconcile/*.json`。

## 5. 尚不可测的部分

答题链路（`API-07~11`、`API-23~32`）尚未实现，因此「答题到统计绘制 P99 < 1s」「峰值 200 次提交/秒」「答案完整性对账」等指标无法验证；`load-driver.mjs` 已预留 `answers` 场景的接入位置。
