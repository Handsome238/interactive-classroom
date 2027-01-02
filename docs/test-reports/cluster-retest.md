# 双实例复测与演示

**Docker Compose 双实例与本机双进程环境均已通过 200 人 × 100 轮正式压测与全量对账。** Docker Compose 环境下，20,000 份集中作答至教师页面首次绘制 **P99 = 664.4 ms**（目标 < 1,000 ms），100 次举手至教师提示首次绘制 **P99 = 166.5 ms**（目标 < 300 ms），全程 0 掉线、0 错误，20,702 条事件连续且 9 项对账全过（`check-load-report.mjs` 返回 `passed: true`）。

## 压测与对账

两个 Java 17 服务通过 Nginx 提供 HTTPS 和 WebSocket，共用 MySQL 8.4（保持 `innodb_flush_log_at_trx_commit=1` 与 `sync_binlog=1` 事务持久性）、Redis 和 RabbitMQ 4。服务、Chrome 教师页面和 200 个学生协议客户端在同一台 Windows 电脑上。每轮答题集中发起，举手安排在教师端显示全部答案后。H 原来的 Docker 环境及故障恢复、备份还原记录见[系统验收报告](h-system-acceptance.md)。

### Docker Compose（正式达标）

2027 年 1 月 2 日，Docker Desktop 4.103.0，16 个逻辑 CPU，分配内存约 7.4 GiB。测试项目 `classroom-perf-0102` 使用 MySQL 8.4（缓冲池 384 MiB、重做日志 256 MiB）、Redis 7.4、RabbitMQ 4，Nginx 入口为本机 18443（启用 `ssl_session_cache` 与 `keepalive 128`）。后端使用本机 Maven 打包的 JAR 按仓库运行阶段构建镜像 `5b624fac5cd5`，前端用仓库 Dockerfile 构建镜像 `19f50c42fa60`。两个实例使用同一后端镜像，Java 堆上限均为 768 MB。测试时为两个后端额外开放回环地址 18080、18082，管理端口改为 28091、28092。

- **30 秒保活预检**：课堂 `4416dea2-e319-4fb1-86dc-5af8e3305c78`，200/200 登录、加入并订阅，30 秒内 0 掉线，共收到 1,200 次心跳响应与 28,732 条服务端推送帧。
- **JIT 预热**：另开课堂 `5980e470-912d-43a5-8249-341d5c0c059c` 完成 200 人 × 5 轮预热。
- **正式验收**：另开课堂 `304a305d-a799-4ec4-9b34-e1984d80da94` 完成 200 人 × 100 轮正式压测。200 人全部订阅，收到 6,600 次心跳响应，0 掉线，单轮 200 人发起跨度最大 **15.25 毫秒**（目标 ≤ 1,000 毫秒）。计时从请求发起到教师页面首次覆盖该回执的绘制确认。[Docker 验收数据](demo/docker-load.json)

| 教师端显示 | 样本量 | P50 | P95 | P99 | 最大值 | 错误数 / 错误率 | 目标与结论 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 答题 | 20,000 | 263.6 ms | 518.3 ms | **664.4 ms** | 1,545.4 ms | 0 / 0% | < 1,000 ms（**通过**） |
| 举手 | 100 | 73.0 ms | 125.4 ms | **166.5 ms** | 175.4 ms | 0 / 0% | < 300 ms（**通过**） |

压测结束后立即在同一 Docker 环境执行 `reconcile.mjs` 与 `check-load-report.mjs`：20,702 条事件严格连续，回放清单与实时快照、数据库上界一致；20,000 份成功回执与教师明细、作答事件、数据库逐条核对 0 缺失、0 多出、0 重复、0 不一致；待发 Outbox 为 0；C1～C7 全部 9 项通过，无跳过，`check-load-report.mjs` 退出码为 0。

### 本机进程（对比基线）

本机使用 Redis 5。课堂 `8f5b537a-e187-43f1-9981-c1e4738a0c9d`。预热 5 轮后，另开一间课堂完成正式测试。200 人全部订阅，收到 7,400 次心跳响应。单轮发起跨度最大 13.23 毫秒，零掉线。计时从请求发起到教师页面首次覆盖该回执的绘制确认。[本机验收数据](demo/native-load.json)

| 教师端显示 | 样本量 | P50 | P95 | P99 | 最大值 | 错误数 / 错误率 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 答题 | 20,000 | 401.3 ms | 639.3 ms | 858.4 ms | 1,235.7 ms | 0 / 0% |
| 举手 | 100 | 75.8 ms | 161.7 ms | 240.5 ms | 303.1 ms | 0 / 0% |

2027 年 1 月 1 日完成压测，1 月 2 日重启原测试库和一个 API 实例做只读核对。20,702 条事件连续，回放与快照上界一致，20,000 份回执和教师明细、作答事件、数据库逐条相符。待发为 0，9 项通过，无跳过。

每轮同时发起 200 个请求，按每个回执对应的教师页面首次绘制计时。P99 取 20,000 份答题中第 19,800 个值和 100 次举手中第 99 个值，严格小于 1,000 毫秒和 300 毫秒才算通过。

### 修复与性能演进

1. **解决过载掉线（1013 OVERLOADED）**：H 初测第一轮后有 100 个连接被关闭，第二次有 120 个。学生推送、心跳巡检和教师消息原来争抢同一队列。改造后每个连接最多排一个巡检任务，教师推送与心跳拆出独立线程池；超出发送缓冲区的慢客户端仍按协议收到 `4408` 重新同步提示。
2. **批量入库与 Outbox 租约发布**：同轮首次提交按学生分别校验资格与限流，一次事务写入答案、事件、待发通知和幂等回执，每人保留独立序号与回执，重试复用原回执。消息按批领取（单批 250、轮询 25 ms），每间课堂先通知本批最高序号，仅对 RabbitMQ 已确认且租约未过期的记录标为 `PUBLISHED`。活跃课堂序号核对间隔从 2 秒缩短为 100 毫秒。
3. **消除 Docker 容器环境数据库热路径放大**：初版 Docker 复测虽已 0 掉线，但受 `performance_schema` 揭示的六类高频开销影响，答题 P99 曾为 3,614.6 ms（随后降至 2,020.7 ms）：
   - **固定到期会话免刷盘写提交**：已登录会话采用固定 8 小时绝对过期，定制 `JdbcIndexedSessionRepository` 更新语句跳过仅因 `LAST_ACCESS_TIME` 触发的 4.8 万次无意义写提交；重登录时显式销毁旧会话。
   - **网关轻量会话核验与按课堂成员变更扫描**：`GatewaySessionVerifier` 改为按 `SESSION_ID` 唯一索引直查 `EXPIRY_TIME`，避免反序列化会话属性表；`RoomWebSocketHandler` 将 `MEMBER_KICKED`/`MEMBER_LEFT` 扫描由按连接 200 倍重复改为按课堂串行共享（同时保持撤权先于事件投影）。
   - **实时订阅单查询与尾部事件共享**：`EventCatchupService.catchupForSubscription` 合并权限、上界与保留下界为单条快照 SQL，复用按课堂有界不可变尾部事件缓存与公布序号缓存，权限与字段裁剪仍按连接独立执行；`RoomStateApplier` 切题时清理旧轮次答案避免快照膨胀。
   - **单轮组提交与连接/缓冲协同**：`AnswerIngress` 升级为单实例每轮最多一个在途事务的组提交队列（并用 `System.nanoTime()` 截止循环修复 `LockSupport.parkNanos` 遗留许可提前唤醒导致的碎片批次）；Hikari 连接池调至 32，Nginx 启用 `ssl_session_cache` 与 `keepalive 128`，MySQL 配置 `innodb_buffer_pool_size=384M` 与 `innodb_redo_log_capacity=256M`（保持完整双 1 持久性）。
   - 最终 Docker Compose 200×100 正式压测答题 P99 从 3,614.6 ms 降至 **664.4 ms**，举手 P99 从 299.8 ms 降至 **166.5 ms**。

### 复测命令

先按[系统验收步骤](../h-acceptance-tasks.md)启动双实例，准备 200 个学生账号和教师账号。保存压测输出的作答与会话两个路径，把对账输出作为第三个路径。

```powershell
node tools/load-driver.mjs --students 200 --rounds 100
$answers = Read-Host '本次 answers.json 的路径'
$sessions = Read-Host '同一课堂 sessions.json 的路径'
node tools/reconcile.mjs --receipts $answers
$audit = Read-Host '本次对账 JSON 的路径'
node tools/check-load-report.mjs $answers $sessions $audit
```

对账默认在 Compose 的 MySQL 容器执行。本机进程部署时，给 `reconcile.mjs` 加 `--mysql-client mysql` 或客户端完整路径，并在当前进程提供 `MYSQL_USER`、`MYSQL_PWD`、`MYSQL_DATABASE`、`MYSQL_TCP_PORT`。仅连接回环地址。演示入口改变时，压测与对账都加相同的 `--base`。原始记录保留在本地 `artifacts`，不提交密码、会话和备份。

## 功能回归

- **后端单测与真实集成测试**：219 项单元测试、135 项集成测试全部通过，0 失败、0 跳过（含真实 MySQL 8.4、双实例 HTTP `TwoNodeClassroomIT` 与真实 Redis 7.4 的 6 项 `RedisStatisticsStoreIT`）。
- **并发与发布器验证**：两个发布器同时领取消息时先选队首候选再按主键竞争锁并复核状态，真实 MySQL 并发领取、租约接管和过期写入保护连续验证通过；`AnswerIngressTest` 验证组提交串行写库与异常隔离。
- **前端与契约**：102 项前端单元测试、8 项工具测试、47 个 HTTP 接口契约检查、OpenAPI 类型一致性检查与生产构建全部通过。
- **Docker 双实例端到端与故障回归**：在新镜像上完整通过 `smoke-auth.py`、`smoke-classroom.py`、`smoke-realtime.mjs`（跨节点登录/注销 4401、踢出 4403、在线状态、回放）、`smoke-answers.mjs` + 9/9 对账、`smoke-student.mjs`（切题 0 误交、断响应找回、回放权限）、`smoke-teacher.mjs`（逆序发题、连麦与文字降级、25 人分页、断线重连）与 `smoke-teacher-replay.mjs`，以及 `fault-drill.mjs` 的 `app-node`（12.2 秒恢复）、`broker` 和 `redis` 三项故障演练。

## 备用课堂与演示

最新 Docker 双实例验证生成的备用课堂为 `231d15e1-1b7b-4d5f-81af-b5bda58a86f7`（已结课，测试库内可按序号回看）。换到答辩电脑后，在项目根目录运行下列脚本即可一键生成新的六人课堂与演示截图。需要开启演示账号，安装 Playwright 和 Chrome/Chromium，并在当前进程提供 `SEED_TEACHER_PASSWORD` 和 `SEED_STUDENT_PASSWORD`。脚本默认使用 Chrome，也可以指定 `CHROMIUM_PATH`。

```powershell
$env:E_TEST_URL = 'https://localhost:8443'
node tools/smoke-teacher-replay.mjs --screenshots
```

脚本会打印新课堂 ID 和各阶段序号，四张截图保存在 `artifacts/demo`（本报告已同步附最新运行截图）。现场演示先用运行中的课堂完成发题和节点切换，停机步骤见 [H5](../h-acceptance-tasks.md)，随后可用备用课堂演示以下内容：

| 演示内容 | 操作与预期 |
| --- | --- |
| 迟到与统计 | 回放定位到 8 和 14。第六人开题后进入，第一轮只有 5 人可答，3 人正确。 |
| 举手和互动 | 定位到 15、16、18，依次出现举手、邀请和课堂留言。 |
| 公布前后 | 学生端定位到 19，解析不可见。定位到 20，出现标准答案和解析。[第一轮回放](demo/replay.png) |
| 二测对比 | 定位到 31 查看二测。返回教师控制台点击“比较两次测验”。第二轮全班 5/6 正确。两轮都作答的 5 人从 60% 提升到 80%。[两轮对比](demo/comparison.png) |
| 知识点与看板 | “诊断与二测”显示共 11 份作答、8 份正确（规则 `diag-v1`，建议巩固）。“监控看板”显示两个健康实例、待投递 0 与作答展示 P99 抽样，无样本项显示“尚无样本”。[诊断](demo/diagnostics.png) · [监控看板](demo/dashboard.png) |

教师端 8 个定位点（8、14、15、16、18、19、20、31）分别用历史快照加增量事件、从初始快照完整回放两种方式核对，显示内容完全一致。

## 跨网络听音记录

同机验证已通过。课堂 `7cad3e40-7bef-4c79-ba2c-b020b1412a7e` 使用两个 Chromium 会话、合成音频源和本机 TURN，直连与强制中继均检测到双向音频，重连后原通话继续，拒绝或迟迟未授予麦克风权限时可转文字；双实例 Docker 下的连麦建立、并发接通冲突处理和文字切换亦由 `smoke-teacher.mjs`（课堂 `26303e28-30fd-404e-88fd-1e4fedb4ec57`）验证通过。两条独立物理网络上的真人实测听音留待答辩前由 H 与 D 用两台设备补填下表。

由 H 和 D 在两台设备上按[跨网步骤](../testing.md#不同网络连麦)各用一条网络。先正常连麦，再给两个课堂链接加 `?rtcRelayOnly=1` 重新建通话。双方轮流读出一句短语，请对方复述。测试中断开一端的信令连接，确认恢复后还能双向通话。只保存路径类型和结果，隐藏 IP、加入码和凭证。

| 模式 | 教师网络 / 学生网络 | 双端路径 | 教师听清学生 | 学生听清教师 | 恢复后通话 |
| --- | --- | --- | --- | --- | --- |
| 正常协商 | 待实测 | 待实测 | 待实测 | 待实测 | 待实测 |
| 强制中继 | 待实测 | 两端应为 relay | 待实测 | 待实测 | 待实测 |
