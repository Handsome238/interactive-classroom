# H 系统验收与复测步骤

**H 负责在完整双实例环境中做系统验收，交付实测报告、原始证据和可复现的演示步骤。** 单人可以完成部署、故障演练、压测和对账。跨网络听音请 D 配合。A 负责整体功能联调和代码检查。

H 已提交[系统验收报告](test-reports/h-system-acceptance.md)。故障演练、备份与还原结果保留在原报告。压测修复、复测结果和演示材料见[双实例复测](test-reports/cluster-retest.md)。跨网络通话使用[双机记录表](test-reports/cluster-retest.md#跨网络听音记录)。

| 顺序 | 做什么 | 完成后应有的证据 |
| --- | --- | --- |
| 1 | H4 部署，复核 H1～H3 | 两个健康实例、跨节点会话、小样本回执与对账结果 |
| 2 | H5、H6 故障恢复，D 配合连麦 | 两项恢复时间、待发消息变化、重投与缓存重建结果、跨网听音记录 |
| 3 | H7 正式压测 | 100 轮发起时间、20,000 份作答、100 次举手、教师页面绘制时间 |
| 4 | H8 对账，H4 备份还原 | 每个故障课堂及压测课堂的对账结果、独立环境还原前后对照 |
| 5 | H9 交付 | 系统验收报告、可复测的脚本与演示资料 |

## 1．启动独立测试环境

以下命令在仓库根目录用 PowerShell 7 执行。准备 Docker Compose、Node.js 24、npm、Python 3。使用独立的测试机或无旧数据的测试项目，先确认 8443、18080、18082、18091、18092、3306、6379、5672、15672 端口可用。故障演练会停服务、清空测试缓存，勿连接共用环境。

```powershell
git pull --rebase origin main
git rev-parse HEAD
docker compose version
node --version
node tools/init-env.mjs
$env:COMPOSE_PROJECT_NAME = 'classroom-h-' + (Get-Date -Format 'yyyyMMddHHmmss')
$env:SEED_ENABLED = 'true'
$env:SEED_STUDENT_COUNT = '200'
$stack = @('-f', 'compose.yml', '-f', 'compose.dev.yml')
New-Item -ItemType Directory -Force artifacts/h | Out-Null
$env:COMPOSE_PROJECT_NAME | Set-Content artifacts/h/project.txt
docker compose @stack config --quiet
docker compose @stack up -d --build --wait --wait-timeout 600
docker compose @stack ps
```

若配置检查或启动失败，先运行 `docker compose @stack logs --tail 100` 排查，确认已启动自己的测试项目后再继续。保留这个终端和项目名。新终端需恢复上面的变量，项目名从 `Get-Content artifacts/h/project.txt` 读取。记录实际提交号、CPU、内存、系统、Docker 配额、网络往返延迟和压测机位置。默认入口为 `https://localhost:8443`。账号为 `teacher01` 和 `student01` 至 `student200`，密码见本机 `.env`。调试端口只用于本机测试。

```powershell
python tools/smoke-auth.py
python tools/smoke-classroom.py
node tools/smoke-realtime.mjs
node tools/metrics-snapshot.mjs
npm install --prefix tools/local playwright
$env:NODE_PATH = (Resolve-Path tools/local/node_modules).Path
& ./tools/local/node_modules/.bin/playwright.cmd install chromium
node tools/smoke-answers.mjs
node tools/reconcile.mjs --receipts artifacts/sample-classroom.json
node tools/load-driver.mjs --students 5 --rounds 2
```

**出现失败先停在这一步。** 两个后端都应健康，教师看板显示 2 个实例。六人课堂应有 11 份回执、8 份正确。5 人小压测应有 10 份作答和 2 次举手绘制确认。等待发消息归零，用第 4 节方法核对小压测输出的 `*-answers.json`。

### H1～H3 只需复核这三点

- **会话限流**　同一教师用两个独立浏览器会话登录，暂停自动轮询。通过开发者工具重发本课堂的请求。会话甲在 1 秒内连续查两次 API-46，预期 200、429。API-47 在另一秒内连发 6 次，每次换新的 `Idempotency-Key`，预期前 5 次成功、第 6 次 429。两组测试中，会话乙在甲超限后立即发同类首个请求，均应成功。检查 429 的 `Retry-After`。参照 `tools/smoke-auth.py` 复用同一会话，分别向 18080、18082 发送请求，不能因换节点多出额度。测试上报使用单独的课堂，避免污染性能数据。
- **逐条对账**　运行 `node --test tools/answer-audit.test.mjs tools/teacher-paints.test.mjs`。确认多页答案、数量相同但 ID 不同、重复记录和迟到的绘制确认都有测试覆盖。
- **入口与负载**　检查 `infra/nginx/default.conf` 中 API 和 WebSocket 都用直接连接地址覆盖外部转发头。执行 `docker compose @stack exec -T web nginx -T` 核对实际加载的配置。结合后端 `forward-headers-strategy` 和调试日志确认来源是入口识别的客户端地址。若登录遇到 429，检查账号、密码和来源限流。保留限流配置，不要靠关闭限流取得成绩。

## 2．故障与恢复

每个场景新建一间课堂，至少保存一份成功作答，教师用 `teacher01`，学生至少包括 `student01`。先开课、发题。浏览器开发者工具打开 Network，保留日志，在 WS 消息里找 `server.hello.payload.instanceId`、`subscribed` 和最后确认的序号。保存每次成功提交响应中的 `answerId`、`roundId`、`roomSeq`，按第 4 节整理。

用同一台控制机的计时器或带时间的录屏记录起止时刻。故障前、故障中、恢复后各跑一次 `node tools/metrics-snapshot.mjs`，停机期间注明无法采集的实例。每次恢复后等两实例健康、待发送记录归零，再做下一项。看板健康数受心跳有效期影响，只作辅助。

### H5 · 节点故障和客户端断网分开测

**T04 要卡在答案已经落库、通知还没发出的时刻。** 普通停机只能证明服务能重启。`fault-drill.mjs` 的 `recoveryMs` 记录容器启动到健康的时间，客户端恢复时间需要单独测。

为稳定复现，可在独立环境临时让 Nginx 优先走 A 节点，B 节点热备。这里的 A、B 指 `app-a`、`app-b` 两个服务。暂停两个节点的待发消息发布，关闭 A 的定时补齐，保留 B 的补齐。以下配置只写入本地 `artifacts/h`。报告注明这是人为控制通知时机的用例，另附默认配置下的正常切换结果。

```powershell
(Get-Content infra/nginx/default.conf -Raw).Replace(
  'server app-b:8080 max_fails=1 fail_timeout=5s;',
  'server app-b:8080 backup;'
) | Set-Content -Encoding utf8NoBOM artifacts/h/primary.conf
@'
services:
  app-a:
    environment:
      SPRING_APPLICATION_JSON: '{"app.realtime.outbox-enabled":false,"app.realtime.reconciler-enabled":false}'
  app-b:
    environment:
      SPRING_APPLICATION_JSON: '{"app.realtime.outbox-enabled":false}'
  web:
    volumes:
      - ./artifacts/h/primary.conf:/etc/nginx/conf.d/default.conf:ro
'@ | Set-Content -Encoding utf8NoBOM artifacts/h/t04.yml
docker compose @stack -f artifacts/h/t04.yml up -d --wait --wait-timeout 240
```

1. 在这套配置下创建课堂。由于暂停了通知，开题后刷新师生页面取得一致快照，确认连接在 `app-a`。记录作答前的序号和提交人数。
2. 学生提交一份答案，保存成功回执。查下面的 SQL，确认已存在答案和事件、通知还未发布，教师未收到该条推送。若已送达，重新做这一轮。
3. 执行 `docker compose @stack stop -t 0 app-a`，从节点停止服务时开始计时。保持原页面，不手动刷新。看到新连接的实例变成 `app-b`、订阅成功、序号覆盖回执，且题目、本人回执、教师统计都正确时停表。**目标为 30 秒内**。记录故障期间 B 从数据库补齐的证据。
4. 无论成功或失败，都用下面命令撤掉覆盖配置。确认待发记录最终为 `PUBLISHED`，同一答案只计一次。再在正常双实例配置下做一次普通切换，分别保留举手等待项和进行中的文字互动，检查切换后仍能撤回举手、沿用原通话继续聊天。

```powershell
docker compose @stack up -d --wait --wait-timeout 240
docker compose @stack ps
```

**查库方法**　在仓库根目录执行 `docker compose @stack exec mysql sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -u$MYSQL_USER classroom'`，替换回执 ID 后在 MySQL 中运行。用 `exit` 退出。

```sql
SELECT a.answer_id, a.round_id, a.room_seq, e.event_id, e.event_type,
       o.status, o.attempts, o.last_error_code
FROM answer a
JOIN room_event e ON e.room_id=a.room_id AND e.room_seq=a.room_seq
LEFT JOIN outbox o ON o.event_id=e.event_id
WHERE a.answer_id='替换为本次答案ID';
```

**客户端断网**　正常配置下只断开教师浏览器的网络（可用开发者工具的 Offline 模式），确认原 WS 已关闭。学生在此期间提交答案并举手。恢复教师网络时开始计时，到重新订阅、统计和举手队列都追平时停止，目标同样为 **30 秒内**。若收到 4408，应先重读 API-22，再从新快照序号续订。断网时长单列。脚本里的 `network` 会断开容器网络，不能替代浏览器断网。

### H6 · 消息和缓存故障

| 用例 | 具体操作 | 通过条件 |
| --- | --- | --- |
| T06 消息中断 | 确认师生连接在不同实例。执行 `docker compose @stack pause rabbitmq`，学生答题、举手。查上面的 SQL，保存积压和另一端补齐情况。随即执行 `docker compose @stack unpause rabbitmq`，持续观察到积压清零。中途报错也要解除暂停 | 提交成功，消息中断期间另一实例能从数据库补齐。恢复后待发送记录为 0，重发未重复计数 |
| T05 重复通知 | 在独立课堂按下方步骤重发同一条通知，并验证队列重投 | 教师人数、选项次数、答案和作答事件均只增加一次。游标不回退 |
| T07 缓存重建 | 在教师页记录某轮统计和回执，确认当前 Compose 项目是专用测试环境，再执行 `node tools/fault-drill.mjs --scenario redis`。重新读取同一轮 API-31、本人答案和实时快照 | 该命令会清空测试 Redis。重建前后提交数、正确数、选项次数和答案 ID 一致。仅看到 Redis 键重新出现还需核对业务数据 |

**T05 重投步骤**　先确认 `app-a` 正常，停止 `app-b`，等师生重连到 A。等旧消息处理完，再让学生提交一份新答案。

1. 打开本机 RabbitMQ 管理页 `http://127.0.0.1:15672`，用本机 `.env` 中的 RabbitMQ 账号登录。在 `classroom.gateway.app-b` 队列取消息，选择取出后重新入队的模式。按 SQL 返回的 `event_id` 找到作答通知，保留重投标记和消息内容。
2. 在交换机 `classroom.events.v1` 用原路由键 `room.<课堂UUID>` 发布相同的 JSON 两次，沿用原消息 ID，内容类型为 `application/json`。只重发通知，不重复写数据库。记录 A 收到通知后的人数和游标。
3. 用 `docker compose @stack start app-b` 恢复 B，等待队列积压和未确认数归零。两端重读快照，按第 4 节对账。若只验证了手工重发，队列重投单独记为待验证。

### H 与 D · 跨网络连麦

按照[不同网络连麦步骤](testing.md#不同网络连麦)配置可信 HTTPS、可达的 TURN 地址和中继端口。两台设备分别接校园网与手机热点，先正常通话，再在两端课堂地址加 `?rtcRelayOnly=1` 强制中继。

- 双方各读一句话，由对方复述，确认两个页面都显示 `data-rtc-path="relay"`。记录网络、路径和双向听音结果。
- 通过 WS 的 `instanceId` 确认正在使用的节点，停掉该节点，检查通话标识、双方状态、能否继续听音或重新协商。再验证拒绝麦克风能继续发文字、结束后能再次邀请。恢复节点。
- 同机的 `node tools/smoke-audio.mjs` 可排查脚本和中继配置。真人听音的结果由两位参与者确认。

## 3．H7 正式压测

确认测试覆盖配置已撤掉，两个实例健康，RabbitMQ 正常，待发送记录为 0。每次使用新课堂。关闭无关程序，记录压测控制器与服务是否同机。若单独部署驱动机，对负载命令加 `--base https://实际入口`，在后端主机上做数据库对账。

从 `18c2132` 起，作答模式会在主动关闭连接前写出同一课堂的 `*-sessions.json`。用它核对订阅、心跳和异常断线时间。先跑 5 人 2 轮检查连通性，再执行保活预检。

```powershell
node tools/load-driver.mjs --students 200 --hold 30
```

确认连接预检通过后，再执行正式测试。

```powershell
node tools/metrics-snapshot.mjs
node tools/load-driver.mjs --students 200 --rounds 100
if ($LASTEXITCODE -ne 0) { throw '保存失败日志和部分样本，排查后用新课堂重测' }
node tools/metrics-snapshot.mjs
```

预检时核实 200 人均登录、加入、订阅且有心跳。正式压测使用同一个控制器记录请求发起和教师页面首次绘制确认，保留输出路径 `artifacts/load/*-answers.json`。每次重跑分开保存。

| 验收项 | 查看字段与判定 |
| --- | --- |
| 持续在线 | 正式课堂 1 名教师、200 名学生。核对同一课堂的逐会话记录，报告心跳与掉线人数 |
| 发起负载 | `batches` 共 100 轮，每轮核对 200 个不同学生账号，`spreadMs` 均不超过 1,000。不要加入随机等待摊平峰值 |
| 答题延迟 | `answerTiming.count` 为 20,000，`answerTiming.p99` **小于 1,000 毫秒** |
| 举手延迟 | `handTiming.count` 为 100，`handTiming.p99` **小于 300 毫秒** |
| 完整性 | 20,000 个不同的成功答案 ID，逐条查到对应答案和事件，零丢失。重复、超时、截止边界和越权请求分别统计 |

报告同时列样本量、P50、P95、P99、最大值、错误数和错误率。P99 将有效样本升序排列，取第 `ceil(0.99 × N)` 个。完成第 4 节对账后，用下方命令复核阈值。缺绘制确认的样本计入错误，不能丢弃后只报成功样本。

## 4．H8 每间课堂独立对账

暂停该课堂写入，等待待发消息归零。正式压测直接用脚本打印的回执文件。故障课堂另存一份 JSON，下面的值全部换成真实响应字段，同一课堂的所有成功回执都放入数组，序号保留为字符串。

```json
{
  "roomId": "课堂UUID",
  "receipts": [
    { "answerId": "答案UUID", "roundId": "轮次UUID", "roomSeq": "18" }
  ]
}
```

```powershell
$receiptFile = Read-Host '输入本轮回执 JSON 的完整路径'
node tools/reconcile.mjs --receipts $receiptFile
if ($LASTEXITCODE -ne 0) { throw '对账失败，检查输出中的差异' }
```

打开新生成的 `artifacts/reconcile/*-<roomId>.json`，核对 `roomId` 与本轮一致。**所有必验项都要 PASS。脚本有 SKIP 时仍可能返回 0。** 只传 `--room` 会跳过成功回执核对，`--no-db` 会跳过数据库检查。

- C0～C5 核对快照、写入上界、事件数量和连续性、待发记录及回放上界。C6 使用 `student01`，所以必须让该学生参加每间待核对的课堂。
- C7a、C7b、C7 对齐教师明细、作答事件、数据库和回执。检查 `audit` 中缺失、多出、重复及轮次或序号不符的记录。重试产生的相同回执单列，数据库及事件不能重复。
- T12 再选提交前、截止后、公布后各一个序号，比对师生回放中的题目、本人答案、统计、队列和文字。公布前学生不能看到答案解析。

正式压测时，按顺序传入同一课堂的三份文件。校验器会重算延迟和每轮发起跨度。缺少会话、出现掉线、对账跳过或 P99 达到上限都会返回非零退出码。

```powershell
$sessionsFile = Read-Host '输入同一课堂的 sessions.json 路径'
$reconcileFile = Read-Host '输入刚生成的对账 JSON 路径'
node tools/check-load-report.mjs $receiptFile $sessionsFile $reconcileFile
if ($LASTEXITCODE -ne 0) { throw '验收未通过，保留本次三份原始记录' }
```

## 5．H4 备份与独立还原

先完成第 4 节，保存要复核的课堂 ID、回执文件和对账 JSON。停止业务写入。下面命令由容器内的工具读写 SQL 文件，避免 PowerShell 改变文件编码。还原使用全新的 Compose 项目和数据卷，原项目保留。下方 `$receiptFile` 选用第 4 节中已核对的正式压测回执。

```powershell
$sourceProject = $env:COMPOSE_PROJECT_NAME
$restoreProject = 'classroom-restore-' + (Get-Date -Format 'yyyyMMddHHmmss')
$dump = "artifacts/h/$restoreProject.sql"
docker compose @stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysqldump --single-transaction --no-tablespaces --set-gtid-purged=OFF -u$MYSQL_USER classroom > /tmp/h-restore.sql'
if ($LASTEXITCODE -ne 0) { throw '备份失败，保留原环境' }
docker compose @stack cp mysql:/tmp/h-restore.sql $dump
if ($LASTEXITCODE -ne 0 -or (Get-Item $dump).Length -eq 0) { throw '检查备份文件' }
Get-FileHash $dump
docker compose @stack stop
$env:COMPOSE_PROJECT_NAME = $restoreProject
docker compose @stack up -d --wait --wait-timeout 240 mysql
if ($LASTEXITCODE -ne 0) { throw '新测试库未就绪' }
if ($env:COMPOSE_PROJECT_NAME -eq $sourceProject) { throw '禁止向原项目导入' }
docker compose @stack cp $dump mysql:/tmp/h-restore.sql
if ($LASTEXITCODE -ne 0) { throw '传输备份失败' }
docker compose @stack exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_PASSWORD mysql -u$MYSQL_USER classroom < /tmp/h-restore.sql'
if ($LASTEXITCODE -ne 0) { throw '还原失败，检查新测试库' }
docker compose @stack up -d --wait --wait-timeout 600
docker compose @stack ps
node tools/reconcile.mjs --receipts $receiptFile
```

用预置账号重新登录，确认两节点健康、原课堂能打开、回放可定位。对比还原前后的 `headSeq`、`eventCount`、答案 ID 集合与各检查项，保存备份校验值和两份结果。确认完成后切回原项目。

```powershell
docker compose @stack stop
$env:COMPOSE_PROJECT_NAME = $sourceProject
docker compose @stack up -d --wait --wait-timeout 240
```

## 6．H9 最终交付

更新现有报告 `docs/test-reports/h-system-acceptance.md`。首屏写明实际部署提交号、测试环境、达标项和未达标项，逐项填写下表。没有实测值的项目填“待验证”。

| 用例或指标 | 目标 | 实测值及样本量 | 结论 | 证据文件或课堂 ID | 失败原因与复测结果 |
| --- | --- | --- | --- | --- | --- |
| 例如 T04 节点恢复 | 30 秒内且答案零丢失 | 待测 | 待验证 | 待填 | 待填 |

- 对照项目计划书第十章列齐 T01～T14。已有的正常课堂、幂等、截止竞争、权限、快照竞态和二测样例可引用 [A 的联调记录](test-reports/a-integration-2026-12-31.md) 及其前一轮记录，注明版本与环境。慢客户端和空可见批次按 [C 的自测步骤](test-reports/c-realtime-selftest-and-drill.md) 补齐，撤权保留 `smoke-realtime.mjs` 的 4403 结果。标明本次实测与引用结果。
- 保留 `artifacts/load`、`artifacts/metrics`、`artifacts/faults`、`artifacts/reconcile` 下的原始结果。手工演练另存故障时刻、恢复时刻、实例变化、积压变化、截图和日志。提交脱敏报告及可复用脚本，原始大文件另行交付。`.env`、SQL 备份、会话和令牌不上传。
- 准备一份演示步骤、一间备用课堂和关键截图。现场按“发布题目 → 学生作答 → 教师统计 → 节点切换 → 原回执仍可查 → 二测 → 课后回放”走一遍。未通过的项目保留复现步骤、相关 ID 和修复后的复测结果。
