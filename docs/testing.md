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

## 节点故障演示入口

```powershell
powershell -File tools/fault-app.ps1 -Instance app-a -Action stop
powershell -File tools/fault-app.ps1 -Instance app-a -Action start
```

脚本仅操作 app-a/app-b，不删除容器数据卷。当前可验证剩余节点继续读取共享 HTTP 会话、课堂状态与当前快照；完整的课堂续课演示还需 C/F 的 WebSocket 补齐与 B 的答案接口。G 的历史快照与回放接口（API-42/43）已可用，可在故障恢复后定位到同一课堂序号并核对状态。

## 语音环境

D 接入 RTC 后，设置 `.env` 的 `TURN_EXTERNAL_IP` 为客户端能够访问的主机地址，`TURN_REALM` 与实际域名一致，执行 `docker compose --profile media up -d turn`。开放 3478 TCP/UDP 和 49160～49200 UDP；云主机还需相应安全组和 NAT 配置。

基线 TURN 配置提供 UDP/TCP 中继，`rtc-config` 不能返回未配置的 `turns:` 地址。需要 TLS 中继时由 D/H 配置 TURN 证书和 5349，再更新部署说明与返回地址。共享密钥只留在后端/部署环境，浏览器拿 10 分钟短期凭证。

## 功能与性能验收交接

H 按项目计划书第十章实现压测；此处不预填“已达标”数据。保存代码提交号、硬件/容器配额、网络条件、原始样本、样本量、失败率、P50/P95/P99 和数据库对账结果。

核心场景为 200 名学生集中提交；答案至教师绘制 P99 < 1 秒、举手至提示 P99 < 300 毫秒、节点恢复目标 30 秒。这些是计划目标。端到端耗时用同一测量控制器时钟，不直接相减两台未校准电脑的时间。

必须包括重复提交、截止竞争、提交成功响应丢失、事务提交后通知前宕机、Redis 清空、空可见事件批次、权限撤销、慢客户端和历史公布状态回放。每个业务模块完成后把对应真实场景加入测试，不用空断言或固定响应充数。

## 本次基线的验证记录

构建和基础测试结果记录在交付说明中。真实 MySQL、Compose 与双实例检查由上述命令和 GitHub Actions 执行；未运行的检查不能记作通过。后续成员可以把实际运行证据提交到 `docs/test-reports`，原始大文件和包含敏感数据的日志留在被忽略的 `artifacts` 中。

A 模块的本地验证见 [2026-12-03 验证记录](test-reports/a-member-verification.md)。E 模块 Step 2（课堂生命周期与成员）的验证见 [2026-12-05 验证记录](test-reports/e-member-step2.md)。G 模块（知识点、诊断、二次测验比较、历史快照与回放）的本地验证见 [2026-12-10 验证记录](test-reports/g-member-verification.md)。C 模块（实时网关、Outbox、事件补齐、跨实例在线通知与限流）的本地与集成验证见 [2026-12-11 验证记录](test-reports/c-member-verification.md)。
