# H 成员交接说明

H 负责的模块为 `edu.classroom.observability`，涵盖课堂演示看板 `API-46`、端到端观测上报 `API-47`、5 分钟滑动窗口的样本聚合、健康应用实例计数，以及第 11.3 节要求的 Micrometer 指标补齐。接口契约沿用 `docs/spec/openapi.json`，未变更前端生成类型。

## 已完成的功能

| 模块/入口 | 实现内容 |
|---|---|
| `API-46` (`GET /api/v1/rooms/{roomId}/observability`) | 教师只读本课堂指标：`healthyAppInstances`、`onlineStudents`、`pendingOutbox`、`oldestPendingAgeMs`、`lastCommittedSeq` 与三个 `MetricWindow`。同一 `REPEATABLE_READ` 一致性读事务内取数，避免各字段来自不同时刻；限流 `OBSERVABILITY` 每会话每秒 1 次，超限返回 429 与 `Retry-After` |
| `API-47` (`POST /api/v1/rooms/{roomId}/telemetry`) | 上报 `ANSWER_RENDER` / `HAND_RENDER` / `RECOVERY` 样本；走公共 `IdempotencyExecutor`，同键重复上报返回原结果且**不再计入窗口**，避免客户端重试把一次测量算成两条；样本不写 `room_event`，限流 `TELEMETRY` 每会话每秒 5 条 |
| `MetricWindowStore` | 5 分钟滑动窗口，按 `roomId + kind` 隔离。窗口写在 Redis 有序集合（`classroom:metric:<roomId>:<kind>`，分数为毫秒时间戳、成员为微秒值 + 实例 + 序号，TTL 10 分钟），**跨实例共享**；Nginx 按连接分发请求时，上报落在 app-a、看板查询落在 app-b 也能读到同一份样本。Redis 不可用时降级为进程内窗口，样本量如实反映 |
| `InstanceRegistry` | 每 5 秒写入 `classroom:instance:<id>`（TTL 30 秒）并登记到集合 `classroom:instances`；健康实例数按存活键计数，不使用 `KEYS` 扫描；Redis 故障时返回 1（仅能确认本实例在服务） |
| 指标补齐 | 新增 `classroom_answer_to_render_seconds`（`scenario`、`clock_mode`）、`classroom_hand_to_render_seconds`（同标签）、`classroom_recovery_seconds`（`fault_type=client_reported`）、`classroom_idempotent_replays_total`（`operation`） |
| 幂等重放计数 | `IdempotencyExecutor` 在返回缓存结果时累加 `classroom_idempotent_replays_total`；标签使用**去掉 UUID 的路径**（如 `POST /api/v1/rooms/{id}/leave`），避免 `roomId`、`userId` 这类高基数取值进入长期指标系统 |
| `compose.observability.yml` + `infra/prometheus/` | 可选叠加的 Prometheus 抓取端，通过 `-f compose.observability.yml` 启用，不影响基础课堂环境；管理端口凭证在容器启动时写入 `password_file`，不落仓库；镜像按 `infra/images.lock.json` 固定 digest（`PROMETHEUS_IMAGE`） |
| `tools/metrics-snapshot.mjs` | 不依赖 Prometheus 的证据采集：带 Basic 认证抓取 18091/18092 的 `/actuator/prometheus`，原始文本落 `artifacts/metrics/`（已忽略），终端打印业务指标摘要 |
| `tools/fault-drill.mjs` | 四类故障注入矩阵：应用实例宕机（T04）、消息组件中断（T06）、缓存清空（T07）、网络断开（4.3）。每次采样「实例健康 + 待发事件」并输出时间线，结束自动恢复；证据落 `artifacts/faults/` |
| `tools/load-driver.mjs` | 基础负载驱动（connections）：N 名学生登录 → 加入课堂 → 建立真实 WebSocket → 心跳保活，输出登录/加入/建连的 P50/P95/P99 与断线数；同一进程单调时钟计时，证据落 `artifacts/load/`。加 `--rounds N` 运行并发作答、举手和教师绘制计时 |
| `tools/reconcile.mjs` | 事实对账：C1 写序号上界三处一致、C2 事件单调完整、C3 事件数=数据库条数、C4 outbox 追平、C5 回放上界一致、C6 学生视角权限隔离、C7 按答案 ID、轮次与课堂序号比对成功回执、事件、教师明细和数据库。证据落 `artifacts/reconcile/`，失败返回退出码 1 |
| 预置学生数量 | `SEED_STUDENT_COUNT`（默认 1，保持既有演示行为）；压测 200 人时设为 200，播种 `student01…studentNN`，已存在账号跳过以免重复计算 BCrypt |

## 与各成员的接入点

| 对接成员 | H 已提供的入口/机制 | 接续与配合要点 |
|---|---|---|
| E（教师端） | `API-46` 返回结构、`API-47` 上报契约 | 看板每 5 分钟窗口按课程设计轮询，**最快每秒 1 次**，超限收到 429 请退避；`MetricWindow.sampleCount=0` 时 `p99Ms` 为 `null`，界面应显示“尚无样本”而不是 0 毫秒 |
| F（学生端） | `API-47` 上报入口 | 上报必须带 `X-CSRF-Token` 与 `Idempotency-Key`；一次测量用同一个键重试；`clockMode` 用 `SAME_CLOCK`（同机测量）或 `CALIBRATED`（跨端校时后的辅助样本） |
| C（实时） | `RateLimitService` 的 `TELEMETRY` / `OBSERVABILITY` 场景 | 两个场景 C 已预留（5/s 与 1/s），H 直接复用，未改限流实现 |
| A（课堂/会话） | `RoomAccess.requireTeacher` / `requireMember`、`classroom_writer.last_seq`、`membership`、`outbox` + `room_event` | 看板只读本课堂；`onlineStudents` 复用 A 的 `RoomPresence.online`，在线判定窗口 15 秒 |
| G（回放/诊断） | — | 不依赖；看板的 `lastCommittedSeq` 与回放 `headSeq` 语义一致，便于现场把两者对齐核对 |
| 全体 | `docker compose` 双实例环境、健康探针、镜像锁 | 见下文部署说明 |

## 本地与集成验证说明

- **契约**：`node tools/check-contract.mjs` 通过，47 个 HTTP 接口、引用、负责人与交接表一致；`API_46`、`API_47` 已同步为 `已实现（MySQL验证）`，`docs/module-handoffs.md` 由 `node tools/sync-contract-index.mjs` 重新生成。
- **后端单元测试**：`mvn verify` 共 **178 项通过**（其中观测模块新增 10 项：P99 取 `ceil(0.99×N)`、空窗口返回 `null`、5 分钟淘汰、课堂隔离、类型隔离、亚毫秒精度、指标名与标签、上报经幂等路径只计入一次）。
- **真实双实例容器端到端验证**（Nginx 8443 + app-a/app-b + MySQL 8.4 + Redis 7.4 + RabbitMQ 4）：
  - `API-46` 首次查询返回 2 个健康实例、待发 0、`lastCommittedSeq="0"`，三个窗口 `sampleCount=0` 且 `p99Ms=null`。
  - `API-47` 上报 `ANSWER_RENDER 185ms` → 200；**同键重放** → 200 且 `X-Idempotent-Replay: true`。
  - 再上报 `HAND_RENDER 90.5ms`，看板变为 `answer=1 条/185.0ms`、`hand=1 条/90.5ms`、`recovery=0 条/null` —— 重放没有重复计数。
  - **跨实例一致性**：连续 3 次看板查询（间隔 1.3 秒，被 Nginx 分发到不同实例）均为 `1 条 / 185.0ms`，证明窗口样本跨实例可见。
  - 连续两次看板轮询返回 **429** 且 `Retry-After=1`。
  - `node tools/metrics-snapshot.mjs` 抓到两个实例的原始指标：app-a 上有 `classroom_idempotent_replays_total{operation="POST /api/v1/rooms/{id}/telemetry"} 1`（重放计数生效，标签已把 UUID 归一为 `{id}`）；app-b 上有 `classroom_answer_to_render_seconds_count{clock_mode="SAME_CLOCK",scenario="client"} 1` 与 `classroom_hand_to_render_seconds_count{clock_mode="CALIBRATED",scenario="client"} 1`。两者分处不同实例，印证了 Micrometer 是实例级、需要按实例聚合。
- **故障演练矩阵**（`node tools/fault-drill.mjs --scenario all`，一次运行四类故障，全部通过）：
  - `app-node`：停止 app-a 后 app-b **全程 healthy**；重启 app-a **11.97 秒**恢复健康。
  - `broker`：暂停 RabbitMQ **32 秒**期间两个实例**保持 healthy**（未因消息组件暂时不可用被判死）；恢复后发布器继续工作。
  - `redis`：`FLUSHDB` 后键数 3 → 0，两个实例保持 healthy，心跳键 **5 秒内**重建为 3 个。
  - `network`：断开 app-a 网络后 **179 秒**转 `unhealthy`（健康检查 12 次失败后才翻转，单次抖动不误判），app-b 全程 healthy；重连后 **9.84 秒**恢复。
  - 每次的时间线与判定写入 `artifacts/faults/*.json`，可直接作为验收证据包原件。
- **基础负载（200 名学生）**：`node tools/load-driver.mjs --students 200 --hold 6 --concurrency 50` 连续两轮均 200/200 登录、加入、建连成功，保活期间**零断线**；登录 P50 1.26~1.38 s / P99 2.65~3.00 s，加入 P50 0.59~0.85 s / P99 1.15~1.20 s，WS 建连 P50 72~90 ms / P99 233~261 ms。每轮之后插入的 5 人小负载也全部 0 断线。证据：`artifacts/load/*.json`。
- 过程中修复了 `RoomWakeupDispatcher` 的锁顺序反转（见上文第 1 条已知限制）与负载驱动自身的 `ack` 缺失。

## 已知限制与后续

1. **已修复（属 C 模块，请 C review）**：满负载后网关死锁——`RoomWakeupDispatcher.wakeup` 在持有 `RoomSubscriptions` 监视器时调用连接回调，与 `connection.lock` 形成锁顺序反转，4 个 `gatewayExecutor` 线程全部停摆，之后所有新连接被 1013 `OVERLOADED` 关闭。现改为「锁内只拷贝监听者、锁外回调」，并补 `RoomWakeupDispatcherTest` 回归用例（无修复时必然超时失败）。修复后 200 人两轮 + 每次紧随的 5 人小负载均 0 断线；复现、线程栈与前后对照见 [H 模块验证记录](test-reports/h-member-verification.md#32-发现的缺陷网关在满负载后死锁已修复)。
2. `classroom_recovery_seconds` 目前只有 `fault_type=client_reported` 一路：客户端上报的恢复样本区分不出故障类型。故障演练阶段由脚本在服务端按 `fault_type=app_node|network|broker|redis` 直接 `Timer.record` 补齐。
3. 看板样本来自登录客户端的 HTTP 上报，允许被伪造，只作交互观测；正式验收的 P99 由可信压测控制器记录原始样本，两者通过 `scenario` 标签区分（客户端上报固定 `client`）。
4. Redis 故障期间样本降级为各实例本地窗口，看板只反映**本实例**观察到的样本；恢复后 Redis 路径重新成为唯一来源。这一降级不影响课堂事实（答案、事件仍在 MySQL）。
5. 作答与举手计时已通过小样本联调。H 在完整部署中运行 200 人、100 轮压测，保存原始回执、教师绘制记录和对账差异。命令见[测试说明](testing.md)。

## 部署说明（双实例）

- 环境变量：`INSTANCE_ID`（`app-a` / `app-b`，用于健康实例计数与看板排查）、`MANAGEMENT_USER` / `MANAGEMENT_PASSWORD`（管理端口 8081 的 Basic 认证）。
- 健康探针：`/actuator/health/liveness` 只看存活，`/actuator/health/readiness` 含数据库检查；Redis 或 RabbitMQ 短暂中断不判 liveness 失败，避免故障演练时容器被自动重启。
- 指标抓取：`/actuator/prometheus` 在管理端口 8081，Nginx 不转发 `/actuator`；课堂入口只暴露 443。
