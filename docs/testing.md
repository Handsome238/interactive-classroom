# 运行与验收

## 当前已配置的检查

| 检查 | 命令 | 验证内容 |
|---|---|---|
| 契约与交接表 | `node tools/check-contract.mjs` | 47 项端点、所有引用解析、模块分工覆盖 |
| 后端基础测试与打包 | `backend/mvnw verify` | 会话轮换、共享存储、固定到期、退出撤销、CSRF、Origin、非法角色字段、JSON 规范化、MySQL 镜像兼容性与摘要一致性 |
| 前端类型与构建 | `npm run build` | Vue/TS 编译和生产静态产物 |
| 前端基础测试 | `npm test` | CSRF/幂等键、网关错误、扫描游标、精确大序号 |
| 契约类型同步 | `npm run api:check` | OpenAPI 重新生成类型后应没有变化 |
| MySQL 集成 | `backend/mvnw -Pintegration verify` | Flyway、事务回滚、并发幂等、容量与版本竞争、权限撤销、快照一致性、双 HTTP 实例；默认需要 Docker |
| 双实例会话 | `python tools/smoke-auth.py` | CSRF 与登录跨实例；退出后另一实例失效 |
| 双实例 A 业务 | `python tools/smoke-classroom.py` | 创建与重试、加入、修改、开课、快照、离开重入、移出撤权、结课、退出 |
| 双实例 C 实时与回放 | `node tools/smoke-realtime.mjs` | WS 来源与会话拦截、跨实例 Outbox→RabbitMQ→WS 推送、跨实例 `presence.changed` 与多连接保护、踢人 `4403`、A+C+G 回放链路（API-42/43→API-41）、跨实例登出 `4401` |

Windows 使用 `mvnw.cmd`，macOS/Linux 使用 `./mvnw`。前端命令在 `frontend` 目录运行。仓库根目录的 `tools/check.ps1`/`tools/check.sh` 串联基础检查。

双实例冒烟先执行：

```powershell
node tools/init-env.mjs
docker compose -f compose.yml -f compose.dev.yml up -d --build --wait --wait-timeout 240
python tools/smoke-auth.py
python tools/smoke-classroom.py
node tools/smoke-realtime.mjs
```

`compose.dev.yml` 只向本机开放数据库、消息管理和后端调试端口。正式课堂入口使用基础 `compose.yml`；不要在公网发布调试覆盖配置。

### 已有本机 MySQL 时运行集成测试

准备独立的 MySQL 8.4 数据库 `classroom_it`，为测试账号授予该库权限，再在同一终端运行：

```powershell
$env:CLASSROOM_TEST_DB_URL = 'jdbc:mysql://127.0.0.1:3306/classroom_it?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:CLASSROOM_TEST_DB_USER = '测试库账号'
$env:CLASSROOM_TEST_DB_PASSWORD = '本机测试库密码'
cd backend
.\mvnw.cmd -B -ntp -Pintegration verify
```

测试使用真实 MySQL 和 Flyway，不会改为 H2。未设置这些环境变量时使用 Docker/Testcontainers；Docker 不可用会报错，不会跳过测试。`TwoNodeClassroomIT` 在测试进程内启动两个独立 Spring/Tomcat 实例，绑定本机随机端口，完成 HTTP 验证后自动关闭。

## 故障演练矩阵

`tools/fault-drill.mjs` 覆盖四类故障，每轮自动采样「实例健康状态 + 待发事件数」，结束后自动恢复环境，并把时间线写入 `artifacts/faults/<时间戳>-<场景>.json`：

```powershell
node tools/fault-drill.mjs --scenario app-node --instance app-a   # T04 应用实例宕机
node tools/fault-drill.mjs --scenario broker                      # T06 消息组件中断
node tools/fault-drill.mjs --scenario redis                       # T07 缓存清空
node tools/fault-drill.mjs --scenario network --instance app-a    # 4.3 网络断开
node tools/fault-drill.mjs --scenario all                         # 依次跑全部
```

| 场景 | 注入方式 | 必须观察到的结果 |
|---|---|---|
| `app-node` | `docker compose stop/start <实例>` | 目标实例停止；另一实例全程 `healthy`；恢复后重新 `healthy` 并记录恢复耗时 |
| `broker` | `docker compose pause/unpause rabbitmq` | 中断期间两个实例**仍然 `healthy`**（不因消息组件短暂中断被判死），恢复后继续发布 |
| `redis` | `redis-cli FLUSHDB` | 清空后 `DBSIZE=0`，两个实例保持 `healthy`，心跳键在 10 秒内自动重建 |
| `network` | `docker network disconnect/connect` | 目标实例 readiness 转 `unhealthy`；另一实例保持 `healthy`；重连后恢复并记录耗时 |

注意两点：

- **`network` 场景较慢**：应用健康检查是 `retries: 12 / interval: 10s`，断开网络后要累计 12 次失败才会被判 `unhealthy`，实测约 170 秒。这不是缺陷，是刻意让单次抖动不触发状态翻转。
- **`outboxPending` 需要业务流量才有意义**：故障期间没有新事件时它保持 0。要验证「消息中断期间积压、恢复后补齐」，在 `broker` 场景中断期间提交答案，再核对恢复后的积压和统计。

单个实例的手工启停仍可用：

```powershell
powershell -File tools/fault-app.ps1 -Instance app-a -Action stop
powershell -File tools/fault-app.ps1 -Instance app-a -Action start
```

该脚本仅操作 app-a/app-b，不删除容器数据卷。

## 举手、连麦与互动恢复

### 启动验收环境

在部署主机运行 `node tools/init-env.mjs`，再修改本地 `.env`。下面的域名和 IP 仅用于说明格式，部署时填实际地址。

```dotenv
HTTPS_PORT=8443
APP_ALLOWED_ORIGINS=https://classroom.example.org:8443
CLASSROOM_TLS_CERTS=/absolute/path/to/classroom-certs
TURN_EXTERNAL_IP=203.0.113.10
TURN_REALM=classroom.example.org
APP_RTC_TURN_URLS=turn:classroom.example.org:3478?transport=udp,turn:classroom.example.org:3478?transport=tcp
```

`CLASSROOM_TLS_CERTS` 指向 HTTPS 证书目录。将域名对应的可信证书链和私钥分别命名为 `localhost.crt` 和 `localhost.key`。本机使用 `https://localhost:8443` 时可留空，继续使用 Compose 生成的证书。两个后端和 coturn 从同一 `.env` 读取 `TURN_SECRET`，浏览器只取得 10 分钟短期凭证。

部署主机需要开放网页入口、TURN 监听端口 3478 TCP/UDP 和中继端口 49160～49200 UDP。主机在 NAT 后时，保持中继端口一对一映射。`TURN_EXTERNAL_IP` 填浏览器可达的 IPv4 地址。当前配置支持 `turn:`，开启 `turns:` 前还需配置 TURN 自己的证书和端口。 [coturn 配置参考](https://github.com/coturn/coturn/blob/master/examples/etc/turnserver.conf)

```powershell
docker compose --profile media up -d --build --wait --wait-timeout 240
docker compose --profile media ps
```

### 不同网络连麦

1. 教师和学生用两台设备登录同一 HTTPS 入口，分别接入不同网络，例如校园网和手机热点。教师开课后，学生输入加入码。在两端的课堂页面加上 `?rtcRelayOnly=1`，用来要求音频走中继。
2. 学生举手，教师确认收到后从队列发出邀请，学生接受。两端允许使用麦克风，各说一句约定好的短语，确认对方能听清。两端均应显示通话中，音频面板的 `data-rtc-path` 应为 `relay`。也可在 Chromium 的 `chrome://webrtc-internals` 检查已选路径的候选类型和双向音频字节数。
3. 结束通话后确认双方状态清空且能重新邀请。再拒绝一次麦克风权限，确认双方可在原互动中继续发文字，教师可以在同一课堂接着完成互动。

记录两端网络类型、通话状态、选中的候选类型和双向听音结果。同机浏览器可以检查中继配置和界面，跨网络验收使用两条实际网络。保存格式化后的结果即可，浏览器的原始通话诊断可能包含临时凭证及网络地址。

### 关闭一个后台实例后恢复互动

1. 在已经开课的课堂完成文字互动并保留一条双方可见的消息。再单独重复一次仅有学生保持举手的场景。保留浏览器开发者工具的网络记录，从 `/ws/v1` 的 `server.hello` 查看当前 `instanceId`。
2. 在部署主机执行 `docker compose stop app-a`。若被观察的浏览器连接到 `app-b`，本轮改为关闭 `app-b`。从发起关闭开始计时。浏览器应自动收到来自另一实例的 `server.hello`，并在 30 秒内恢复当前页面。观察端无需刷新或重新登录。
3. 在文字场景中确认仍是同一 `callId`、旧消息不重复出现且双方可再发一条消息，随后正常结束互动。在举手场景中确认教师仍能看到原等待项，学生仍能撤回。记录故障前后实例、恢复耗时、互动标识和观察结果。每轮用 `docker compose start app-a` 或 `docker compose start app-b` 恢复被关闭的实例，确认两个实例正常后再进行下一轮。

## 浏览器联调与作答压测

在独立测试环境运行。先启动课堂，确保 `.env` 中的教师和学生密码与预置账号一致。小样本需要至少 6 个学生账号，正式压测设置 `SEED_STUDENT_COUNT=200` 并重新启动后端。浏览器脚本从仓库根目录加载 Playwright。首次使用可将依赖装在忽略目录中。

```powershell
npm install --prefix tools/local playwright
$env:NODE_PATH = (Resolve-Path tools/local/node_modules).Path
& ./tools/local/node_modules/.bin/playwright.cmd install chromium
node tools/smoke-student.mjs
node tools/smoke-answers.mjs
node tools/reconcile.mjs --receipts artifacts/sample-classroom.json
node tools/load-driver.mjs --students 5 --rounds 2
```

本机默认入口为 `https://localhost:8443`。可用 `CHROMIUM_PATH` 指定浏览器程序。学生脚本接受 `STUDENT_TEST_URL`，会模拟首题请求失败、第二题响应丢失，再检查回执和回放权限。答题和负载脚本使用 `--base`。

### 师生连麦与回放

沿用上面的 Playwright 环境，先在本机独立测试库准备演示账号，设置 `SEED_TEACHER_PASSWORD` 和 `SEED_STUDENT_PASSWORD`。教师脚本至少需要 25 名学生账号，六人回放至少需要 6 名。入口需允许浏览器使用麦克风，使用本机 HTTP 或受信任的 HTTPS 地址。

```powershell
$env:AUDIO_TEST_URL = "https://localhost:8443"
$env:E_TEST_URL = $env:AUDIO_TEST_URL
node tools/smoke-audio.mjs
node tools/smoke-teacher.mjs
node tools/smoke-teacher-replay.mjs
```

- 连麦脚本需要可用的 TURN 地址和临时凭据。脚本向两个独立的浏览器会话注入测试音轨，检查直连和强制中继时双方收到的音频数据，重建学生端信令连接后再检查一次。拒绝麦克风和一直不处理授权都应转为文字并保留原通话。脚本不录音。
- 教师脚本检查逆序开题、统计、举手、成员分页和重连。回放脚本要求打开历史快照调度，逐个比对从初始状态重建和从中途快照继续播放的结果。

### 正式压测

H 确认两台应用实例、Redis、RabbitMQ 和 MySQL 正常后运行正式压测。每轮等待教师页面显示当前题，所有在线学生并发发起作答，再由一名学生举手。控制器用同一单调时钟记录发起时间和首次覆盖该回执的绘制确认。每轮都记录发起跨度，超过 1 秒、回执缺失或教师页面没有绘制确认时会报错。

```powershell
node tools/load-driver.mjs --students 200 --rounds 100
if ($LASTEXITCODE -ne 0) { throw '请先检查本轮失败记录' }
$report = Get-ChildItem artifacts/load/*-answers.json | Sort-Object LastWriteTime -Descending | Select-Object -First 1
$sessions = Get-ChildItem artifacts/load/*-sessions.json | Sort-Object LastWriteTime -Descending | Select-Object -First 1
node tools/reconcile.mjs --receipts $report.FullName
if ($LASTEXITCODE -ne 0) { throw '对账失败' }
$audit = Get-ChildItem artifacts/reconcile/*.json | Sort-Object LastWriteTime -Descending | Select-Object -First 1
node tools/check-load-report.mjs $report.FullName $sessions.FullName $audit.FullName
if ($LASTEXITCODE -ne 0) { throw '正式压测未通过' }
```

以上命令适用于同一时间只运行一场测试。多场同时运行时，请按课堂 ID 指定三份文件。校验器会核对课堂 ID，重新计算每轮的发起跨度和绘制 P99，并拒绝跳过对账的报告。示例见[双实例复测](test-reports/cluster-retest.md)。

报告中的 `batches`、`answers`、`hands` 和 `receipts` 是本次测试的原始记录。正式验收要核实 100 个批次、20,000 个唯一答案、100 份举手记录、零缺失和 P99 目标。出现 `error` 时保留部分样本并排查失败步骤。每次对账前先停止该课堂写入，等待 Outbox 追平。

## 事实对账

`tools/reconcile.mjs` 把「API 看到的」「数据库里存的」「回放读到的」三份表示逐项对齐，对应计划书 10.2 的「答案完整性」「回放一致性」：

```powershell
node tools/reconcile.mjs                    # 自动选教师最近创建的课堂
node tools/reconcile.mjs --room <roomId>    # 指定课堂
node tools/reconcile.mjs --no-db            # 只做纯 API 对账（不查数据库）
```

| 编号 | 检查 | 口径 |
|---|---|---|
| C1 | `classroom_writer.last_seq` = 快照 `throughSeq` = `MAX(room_seq)` | 三处写序号上界必须一致 |
| C2 | 事件序号单调、无重复、`scannedThroughSeq` 到达上界 | 分页拉取全量事件，逐条校验 |
| C3 | API 事件数 = 数据库 `room_event` 条数 | 教师视角应看到全部事件 |
| C4 | 本课堂 outbox 无未发布记录 | `status <> 'PUBLISHED'` 计数为 0 |
| C5 | `/replay` 的 `headSeq` = 实时快照 `throughSeq` | 回放上界与实时一致 |
| C6 | 学生视角不含他人私有事件，且游标仍推进到上界 | 权限过滤不改变扫描区间（接口文档 5.4） |
| C7 | 成功回执集合 = 数据库 `answer` 集合 | 传入 `--receipts`。逐页读取全部轮次和作答，核对 ID、轮次、序号。回执可重复，答案和对应事件须各有一条 |

证据写入 `artifacts/reconcile/<时间戳>-<roomId>.json`；任一检查失败时退出码为 1，可直接接进 CI 或验收脚本。

## 功能与性能验收交接

H 按项目计划书第十章组织正式压测。保存代码提交号、硬件/容器配额、网络条件、原始样本、样本量、失败率、P50/P95/P99 和数据库对账结果。

核心场景为 200 名学生集中提交；答案至教师绘制 P99 < 1 秒、举手至提示 P99 < 300 毫秒、节点恢复目标 30 秒。这些是计划目标。端到端耗时用同一测量控制器时钟，不直接相减两台未校准电脑的时间。

必须包括重复提交、截止竞争、提交成功响应丢失、事务提交后通知前宕机、Redis 清空、空可见事件批次、权限撤销、慢客户端和历史公布状态回放。每个业务模块完成后把对应真实场景加入测试，不用空断言或固定响应充数。

## 指标采集（Prometheus）

两个后端实例在管理端口 8081 暴露 `/actuator/prometheus`，需要 HTTP Basic（`MANAGEMENT_USER` / `MANAGEMENT_PASSWORD`，角色 `OPS`）。基础环境不启动抓取端；需要指标证据时叠加观测扩展：

```powershell
docker compose -f compose.yml -f compose.observability.yml up -d --wait --wait-timeout 240
docker compose -f compose.yml -f compose.observability.yml ps
```

- 打开 <http://127.0.0.1:9090>，在 **Status → Targets** 中确认 `classroom-app` 的两个目标都是 `UP`。
- 常用查询：`classroom_outbox_pending`、`classroom_ws_connections`、`classroom_outbox_oldest_age_seconds`、`classroom_idempotent_replays_total`、`histogram_quantile(0.99, rate(classroom_answer_to_render_seconds_bucket[5m]))`。
- 页面查询 `histogram_quantile` 前，`classroom_answer_to_render_seconds` 需要先有样本：教师端或压测控制器调用 `API-47` 上报。
- 凭证不写入仓库：容器启动时把 `MANAGEMENT_PASSWORD` 写入 `password_file`，再把 `MANAGEMENT_USER` 替换进 `infra/prometheus/prometheus.tmpl.yml`。
- 数据保留 7 天，卷名为 `prometheus-data`；停止抓取端用 `docker compose -f compose.yml -f compose.observability.yml down`（不加 `-v` 保留数据）。
- 抓取端只绑定 `127.0.0.1:9090`，不对外发布；课堂入口仍只有 Nginx 的 443。

### 不起 Prometheus 也能出证据

拉不到 `prom/prometheus` 镜像时（例如镜像仓库不稳定），直接抓两个实例的管理端口即可得到同一批指标：

```powershell
node tools/metrics-snapshot.mjs
```

脚本从 `.env` 读取 `MANAGEMENT_USER` / `MANAGEMENT_PASSWORD`，用 Basic 认证请求 `127.0.0.1:18091` 与 `127.0.0.1:18092` 的 `/actuator/prometheus`，把原始文本存到 `artifacts/metrics/<时间戳>-<实例>.prom`（`artifacts/` 已被忽略），并在终端打印本项目业务指标的摘要。

注意 Micrometer 指标是**实例级**的：一次上报只落在被分发到的那个实例上，跨实例的完整数值需要两个文件相加，或交给 Prometheus 聚合。报告里要写明这一点。

## 本次基线的验证记录

构建和基础测试结果记录在交付说明中。真实 MySQL、Compose 与双实例检查由上述命令和 GitHub Actions 执行；未运行的检查不能记作通过。后续成员可以把实际运行证据提交到 `docs/test-reports`，原始大文件和包含敏感数据的日志留在被忽略的 `artifacts` 中。

A 模块的本地验证见 [2026-12-03 验证记录](test-reports/a-member-verification.md)。E 模块 Step 2（课堂生命周期与成员）的验证见 [2026-12-05 验证记录](test-reports/e-member-step2.md)。G 模块（知识点、诊断、二次测验比较、历史快照与回放）的本地验证见 [2026-12-10 验证记录](test-reports/g-member-verification.md)。C 模块（实时网关、Outbox、事件补齐、跨实例在线通知与限流）的本地与集成验证见 [2026-12-11 验证记录](test-reports/c-member-verification.md)。
