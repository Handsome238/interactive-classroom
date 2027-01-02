# H · 系统验收报告

2026-12-31 · H（部署、观测、压测、故障演练、对账、备份还原）

**最新结论：Docker Compose 双实例 200 人 × 100 轮正式压测已修复并达标通过（答题 P99 = 664.4 ms < 1,000 ms，举手 P99 = 166.5 ms < 300 ms，0 掉线，0 错误，9/9 对账全过），详见[双实例压测与对账复测](cluster-retest.md)及[Docker 验收数据](demo/docker-load.json)。** 下表保留 H 在 12 月 31 日的首次验收基线，便于对照修复前后变化。

原环境中的部署、限流、故障恢复、消息与缓存故障、对账、备份还原和回放对比已通过；初测时 200 人连续答题在第一轮后因网关执行器过载出现掉线，该问题已定位修复并在同构 Docker Compose 双实例环境中复测通过。

- **首次基线提交号**：后端镜像 `97c6822dcb60` 由远端 main `265e524` 的工作区构建；前端镜像 `87e7d63ba4c2` 含缩短 WebSocket 上游连接超时的改动。合入 main 后对应提交为 `58f4573`，逐会话记录对应 `18c2132`。复测镜像与最新结果见[双实例复测](cluster-retest.md)。
- **首次测试环境**：Windows 10 + Docker Desktop（WSL2 后端），8 逻辑 CPU / 5.8 GiB，Docker Engine 29.10.1，Compose v5.8.1。独立测试项目 `classroom-h-20261231201900`（`compose.yml` + `artifacts/h/dev-ports.yml`），app-a / app-b 双实例，MySQL 8.4、Redis 7.4、RabbitMQ 4、Nginx 8443。200 个预置学生账号、1 个教师账号。
- **已达标项**：部署 smoke、会话限流、跨节点、T04 节点恢复、客户端断网、普通切换、T05/T06/T07、T12 回放、备份还原，以及**复测通过的 200 人 × 100 轮正式压测与全量对账**。
- **仅余待双机实测项**：H+D 两条独立物理网络上的真人跨网络连麦听音（同机双浏览器直连与强制 TURN 中继及降级文字已验证通过）。

## 验收总表（H 实测项）

| 用例或指标 | 目标 | 实测值及样本量 | 结论 | 证据文件或课堂 ID | 失败原因与复测结果 |
| --- | --- | --- | --- | --- | --- |
| 部署与冒烟（H4） | 双实例健康、冒烟全过 | 6 服务 healthy；auth / classroom / realtime 冒烟全过；六人课堂 11 份回执、8 份正确；对账 9 项全过；5 人 2 轮 10 份作答、2 次举手 | 通过 | `artifacts/h/h4-smoke.log`；课堂 `fc7763c2-618d-4c4a-829d-5478c15ed8d5` | 本机 3306 被原生 `mysqld` 占用，改用 `artifacts/h/dev-ports.yml`（只少映射该端口） |
| 会话限流（H1） | 同会话超限、另一会话不受影响 | API-46：200、429（Retry-After 1）；B 会话 200；API-47：5×200、429；B 会话 200 | 通过 | `artifacts/h/h1-limits.log` | — |
| 入口转发头（H1～H3） | Nginx 覆盖外部转发头 | `X-Forwarded-For $remote_addr`，API 与 WebSocket 均如此 | 通过 | `infra/nginx/default.conf` | — |
| 逐条对账单测（H3） | 多页、错号、重复、迟到帧 | `node --test` 5/5 通过 | 通过 | `tools/answer-audit.test.mjs`、`tools/teacher-paints.test.mjs` | — |
| T04 提交后宕机（H5） | 30 秒内恢复、答案零丢失 | 教师页 3199 ms、学生页 2993 ms；答案 1 份；outbox `PENDING` → `PUBLISHED`；答案计数 1 | 通过 | `artifacts/h/h5-t04.json`；课堂 `a9e27369-8158-43a9-bba7-639ff73924f0` | 首次 45 秒未恢复：`/ws/v1` 缺 `proxy_connect_timeout`（默认 60 s）；加 2 s 与 `proxy_next_upstream` 后复测 3.2 s |
| 客户端断网（H5） | 30 秒内追平 | 恢复网络后统计 206 ms、举手队列 207 ms；断线期间连接状态为 `offline` | 通过 | `artifacts/h/h5-offline.json`；课堂 `f22ca139-f51b-4ebb-ac0c-20a12919721c` | 仅 `setOffline` 不会关闭已建立的 WebSocket（第一次测得的数据无效）；改用 `routeWebSocket` 断线后复测 |
| 普通双实例切换（H5） | 等待举手可撤回、文字通话可续 | 同一 `callId`；撤回举手 200；切换后发消息 201 | 通过 | `artifacts/h/h5-switch.json`；课堂 `464b2d76-e199-480c-a1fe-00cea4927e71` | — |
| T06 通知中断（H6） | 积压可见、答案持久化、恢复补齐不重复 | 暂停 4 秒：待发 4、库中统计 submitted=1；恢复后待发 0、答案计数 1 | 通过 | `artifacts/h/h6.json`；课堂 `abe85d99-96ed-4b53-b891-59736484ae3b` | 第一版脚本第二轮开题前未关第一轮，报 `ROUND_ALREADY_OPEN`，修正后重跑 |
| T05 消息重复（H6） | 统计不重复、游标单调 | 重投 1 条通知（`e8c3610e-…`，roomSeq 11）：事件 12→12、答案 3→3、提交数 1 | 通过 | `artifacts/h/h6.json` | — |
| T07 缓存重建（H6） | 清空 Redis 后同一计数 | 前后统计一致（2 提交 / 2 正确 / throughSeq 12），个人作答 roomSeq 6 一致；Redis 键 7→4 | 通过 | `artifacts/h/h6.json` | — |
| 200 人保活 30 秒（H7 预检） | 0 掉线 | 200/200；掉线 0；登录 P50 1149.6 ms、加入 P50 1124.4 ms、WS P50 99.2 ms；pong 1200 | 通过 | `artifacts/h/h7-hold30.log`；课堂 `cc6bd1c2-e0f9-485a-b9d3-7e75b394a4ad` | — |
| **200 人 × 100 轮（H7 正式）** | **20,000 份作答（P99 < 1000 ms）、100 次举手（P99 < 300 ms）、无掉线** | **初测：第 1 轮后 100/200 连接 `1013 OVERLOADED`；复测（Docker 双实例）：20,000 份作答 P99 = 664.4 ms、100 次举手 P99 = 166.5 ms、0 掉线、0 错误、9/9 对账全过** | **复测通过** | 初测 `4ec613f3-…`；复测课堂 `304a305d-a799-4ec4-9b34-e1984d80da94`、[docker-load.json](demo/docker-load.json) | 拆分教师/心跳线程池、单轮组提交、共享会话免刷盘与尾部事件缓存后复测达标，详见[双实例复测](cluster-retest.md) |
| 对账（H8） | C0～C7 全过、无 SKIP | 压测课堂 9 项全过（200 份回执）；故障课堂 9 项全过（1 份回执） | 通过 | `artifacts/reconcile/2026-12-31T13-34-27-718Z-4ec613f3-….json`、`…13-36-28-256Z-a9e27369-….json` | — |
| 备份与独立还原（H8 / 第 5 节） | 新项目还原后一致 | mysqldump 3094.9 KB，SHA256 `5374B952…E7CB3`；还原项 `classroom-restore-20261231213737` 6 服务 healthy；对账 9 项全过；`headSeq` 406→406、`eventCount` 406→406 | 通过 | `artifacts/h/restore.json`、`h8-restore-reconcile.log` | — |
| T12 回放对账（H8） | 多序号、师生一致 | 序号 5（提交前）/ 13（截止后）/ 14（公布后），7 项检查通过；公布前学生无解析、公布后可见 | 通过 | `artifacts/h/h8-t12.json`；课堂 `efa2b52f-1823-45db-82f2-8899c33d9393` | 第一版校验把“提交前也要有消息/举手”写反、把学生看不到他人举手当失败；修正后通过 |
| H+D 跨网络连麦 | 两台设备不同网络、TURN 中继 | 待验证 | 未验证 | — | 需 D 配合 |

## 项目计划 T01～T14 覆盖

| 用例 | 目标 | 本次 / 引用 | 结论 | 证据 |
| --- | --- | --- | --- | --- |
| T01 正常课堂 | 状态合法、答案与统计一致、回放可定位 | 本次 H4 冒烟与对账；引用 A 联调 | 通过 | 本报告总表；[A 联调](a-integration-2026-12-31.md) |
| T02 重复提交 | 同键一致、冲突有码、一次生效 | 引用 A/B 联调 | 通过（引用） | [A 联调](a-integration-2026-12-31.md)、[B 验证](b-member-verification.md) |
| T03 截止竞争 | 服务端判定、拒绝可解释 | 引用 A/B 联调 | 通过（引用） | 同上 |
| T04 提交后宕机 | 30 秒内、答案零丢失 | 本次 3199 / 2993 ms | 通过 | 本报告总表 |
| T05 消息重复 | 不重复累加、游标单调 | 本次重投后事件/答案不变 | 通过 | 本报告总表 |
| T06 通知中断 | 积压可见、恢复补齐 | 本次待发 4→0 | 通过 | 本报告总表 |
| T07 缓存重建 | 统计恢复同一计数 | 本次前后一致 | 通过 | 本报告总表 |
| T08 游标与权限 | 空可见页不泄露、不重复请求 | 引用 C 自测；本次对账 C6 通过 | 通过 | [C 自测](c-realtime-selftest-and-drill.md) |
| T09 快照竞态 | 无缺失、无重复生效 | 引用 A 联调 | 通过（引用） | [A 联调](a-integration-2026-12-31.md) |
| T10 音频流程 | 名额释放、非通话方不可发信令 | 引用 D；跨网络部分未验证 | 通过（引用）；跨网未验证 | [A 联调](a-integration-2026-12-31.md) |
| T11 诊断边界 | 边界精确、空分母 null | 引用 G 记录 | 通过（引用） | [G 验证](g-member-verification.md) |
| T12 回放对账 | 题目、本人答案、统计、文字一致 | 本次 3 个序号 × 2 个视角 | 通过 | 本报告总表 |
| T13 身份隔离 | 鉴权拒绝或按权限裁剪 | 引用 A/B/C 记录 | 通过（引用） | [A 联调](a-integration-2026-12-31.md) |
| T14 部署复现 | 清洁环境双实例、恢复记录可核对 | 本次部署 + 独立还原 | 通过 | 本报告总表 |

## 实测说明

### 故障演练（H5）

- T04 用 `artifacts/h/t04.yml` 暂停两个实例的 outbox 发布、关闭 app-a 的补齐，并把 Nginx 改为 app-a 主、app-b 备。教师页在答案落库后仍显示 0 份，确认通知未发出；停 app-a 后学生页 2993 ms、教师页 3199 ms 恢复，outbox 最终 `PUBLISHED`、答案只计一次。
- 浏览器断网用 `routeWebSocket` 在断网期间关闭并拒绝 WebSocket、同时 `setOffline` 阻断 HTTP，恢复后统计 206 ms、举手 207 ms 追平。
- 普通切换用 200 个等待账的课堂：停止 app-a 后同一 `callId` 仍在，等待中的举手仍在队列，撤回 200、发消息 201。

### 消息与缓存（H6）

- 暂停 RabbitMQ 期间 outbox 待发 4 条，数据库统计 `submitted=1`；恢复后待发 0、答案计数 1。
- 按原路由键 `room.<roomId>` 重投同一通知（同 `message_id`）：事件数、答案数、统计数都不变。
- `FLUSHDB` 后同一 API-31 与个人作答返回一致。

### 压测（H7）

- 预检 `--students 200 --hold 30`：200/200，0 掉线。
- 正式 `--students 200 --rounds 100`：只完成第 1 轮（200 份答案、发起跨度 13.4 ms、举手绘制 403.5 ms），随后 100/200 连接被 `1013 OVERLOADED` 关闭，脚本以“有学生已断线”退出。`--rounds 2` 复测仍复现（120/200 被关）。原始失败样本和日志由 H 本机保留。
- 复测命令：`node tools/metrics-snapshot.mjs` → `node tools/load-driver.mjs --students 200 --rounds 100` → `node tools/metrics-snapshot.mjs`。

### 对账与回放（H8）

- 两次 `reconcile --receipts`（压测课堂 200 份、故障课堂 1 份）均 9 项全过，无 SKIP。
- T12 在回放页用“定位序号”分别看 5 / 13 / 14，师生两个账号比对题目、本人答案、统计、举手队列和文字；提交前和截止后学生看不到解析，公布后显示。

## 环境说明与偏差

- 本机 3306 被一个原生 `mysqld` 占用，测试项目改用 `artifacts/h/dev-ports.yml`（与 `compose.dev.yml` 相同，只去掉 mysql 的宿主端口映射）。对账、故障演练都通过 `docker compose exec mysql` 访问数据库，不依赖宿主 3306。
- 运行 `reconcile.mjs` 等需要 `docker compose exec` 的工具前必须设置 `COMPOSE_PROJECT_NAME`（从 `artifacts/h/project.txt` 读取），否则会连到默认项目。
- `.env`、SQL 备份、会话和令牌不上传；原始大文件（`artifacts/load`、`artifacts/metrics`、`artifacts/faults`、`artifacts/reconcile`）保留在本机另交。

## 演示步骤（现场）

1. 发布题目 → 学生作答 → 教师统计（`smoke-answers` 或手工课堂）
2. 节点切换（停 app-a，观察 3 秒左右恢复，原回执仍可查）
3. 二测（引用 A 的二测记录）
4. 课后回放（T12 三个序号）
5. 打开[复测记录与备用课堂](cluster-retest.md)，展示关键截图和完整对账结果。跨网连麦按双机表记录。
