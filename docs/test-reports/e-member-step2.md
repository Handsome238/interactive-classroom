# E 模块验证记录（Step 2：课堂生命周期与成员）

日期：2026-12-05。范围：教师端课堂控制台的课堂信息修改、开始/结束课堂、成员名单与移出、快照序号安装。题库、轮次、统计、连麦、诊断、看板和回放仍为占位，等 B/D/G/H 接口合并后接续。

## 环境

- Windows、Node 24.18.0、npm 11.16.0、JDK 21.0.7（Maven 以 `-Denforcer.skip=true` 跳过 JDK 17 的 enforcer 规则）。
- 临时 MySQL 8.0.46（127.0.0.1:3307，独立数据目录），后端 `spring-boot:run` 启动于 8080，Flyway 应用 V001/V101/V102。
- 后端关闭 Redis、RabbitMQ 监听、Outbox 发布、补偿巡检与心跳检查开关，用于验证无中间件时的基础链路；临时库与进程在验证后删除，不涉及本机 3306 实例。
- 前端在 `frontend` 目录执行 `npm run typecheck`、`npm test`、`npm run build`。

## 前端结果

- `vue-tsc -b` 通过；`npm run build` 通过（产物 120.10 kB JS / 6.20 kB CSS）。
- `npm test` 共 9 个文件 **39 项通过**，其中 Step 2 新增 `state/room-console.test.ts` 9 项：首屏安装快照序号、开始课堂带 `expectedVersion`、版本冲突重读且不自动重试、结束课堂、修改信息、成员分页去重、移出成功标记 KICKED、空原因不发请求、会话失效标记重新登录。
- `node tools/check-contract.mjs` 47 项接口一致；教师端 `api/requests.ts` 的 `CONTRACT_ENDPOINTS` 由 `api/contract.test.ts` 对照 `docs/spec/openapi.json` 校验。
- 以上均未提交，保存在本地工作区。

## 真实接口流程

教师与学生各自使用独立 Cookie 会话，全部写请求带 `X-CSRF-Token` 与 `Idempotency-Key`（UUID），`Origin: http://127.0.0.1:5173`。

| 步骤 | 操作 | 结果 |
|---|---|---|
| T01 | 教师登录；建课（标题「数据库事务」，容量 30） | 登录 200；建课 **201**，`CREATED`、`version=1`、返回 6 位加入码 |
| T01 | `PATCH /rooms/{id}` 改标题与容量，`expectedVersion=1` | **200**，`version=2`，标题与容量已更新 |
| T01 | `POST /rooms/{id}/start`，`expectedVersion=2` | **200**，`RUNNING`、`version=3` |
| T02 | 用旧版本 `expectedVersion=2` 再次开始 | **409 `VERSION_CONFLICT`**（前端重读课堂并提示教师重新确认） |
| T03 | 课堂 RUNNING 时 `PATCH` 修改信息，`expectedVersion=3` | **409 `ROOM_STATE_INVALID`**（前端提示「课堂已开始或容量小于已加入学生数」） |
| T04 | 学生登录，`POST /memberships` 凭加入码进入 | 登录 200；加入 **200**，`JOINED`，`online=false`（无 WebSocket 心跳） |
| T05 | 教师 `GET /members?limit=20` | **200**，1 名成员「学生示例」，`online=false` |
| T06 | 教师 `POST /members/{userId}/kick`，原因「Step 2 验证移出」 | **200**；再查名单为 `KICKED`、`online=false` |
| T07 | `GET /rooms/{id}/snapshot`（课堂进行中） | **200**，`throughSeq=4`，`room.state=RUNNING`，`statistics=null` |
| T08 | `POST /rooms/{id}/end`，`expectedVersion=3`；再次读取快照 | **200**，`ENDED`、`version=4`；快照 `throughSeq=5`、`room.state=ENDED` |

`throughSeq` 与事件数一致：建课 0 → 修改、开始、加入、移出各一条 → 4 → 结课一条 → 5。

## 关键判定

- **版本冲突不自动重试**：旧 `expectedVersion` 的写请求返回 409 后，前端只重读课堂并把最新版本与状态交给教师确认，不把版本号加一后重复提交。
- **幂等键按逻辑操作保存**：同一内容在超时或 5xx 后重试会复用原键；内容变化（如新的 `expectedVersion`）生成新键。Step 1 已用同键重放验证过 200 与同一 `roomId`。
- **在线状态是采样观测**：没有 WebSocket 心跳时成员显示离线；该字段不参与作答资格判断，成员资格仍以数据库为准。
- **容量规则**：后端条件是「容量小于已加入人数」才拒绝。1 名已加入学生时把容量改为 1 被接受（1 不小于 1），符合规则；该分支由 A 的 `RoomManagementIT` 覆盖，前端在提交前用已加载的成员数做同口径校验。

## 未验证与限制

- 浏览器中的人工点击未执行：当前环境没有浏览器自动化工具，页面交互由单元测试与生产构建覆盖，接口路径由契约测试覆盖。
- 在线（`online=true`）未验证：需要 C 的 WebSocket 心跳链路，属 Step 4 起的联调内容。
- 成员分页只验证了单成员与游标字段存在，未造 20 人以上的数据。
- 题库、轮次、统计、连麦、诊断、看板、回放页面尚未实现，仍返回 404（B/D/G/H 未合并）。

## 复现

```powershell
# 后端（临时 MySQL 需先建库 classroom 与用户 classroom）
$env:JAVA_HOME = 'E:\java\jdk21'
$env:MAVEN_OPTS = '-Denforcer.skip=true'
$env:DB_URL = 'jdbc:mysql://127.0.0.1:3307/classroom?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:DB_USER = 'classroom'; $env:DB_PASSWORD = '<临时库密码>'
$env:SEED_ENABLED = 'true'; $env:SEED_TEACHER_PASSWORD = '<教师密码>'; $env:SEED_STUDENT_PASSWORD = '<学生密码>'
$env:APP_COOKIE_SECURE = 'false'; $env:APP_ALLOWED_ORIGINS = 'http://127.0.0.1:5173'
cd backend; .\mvnw.cmd -B -ntp spring-boot:run

# 前端
cd frontend; npm run dev
```

## 关联

- A 的课堂与成员实现说明见 [A 成员交接说明](../a-member-handoff.md)；接口状态见 [模块交接与接口状态](../module-handoffs.md)。
- 教师端目录与约定见 [features/teacher README](../../frontend/src/features/teacher/README.md)。
