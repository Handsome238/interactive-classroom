# 在线互动课堂系统

分布式实时系统课程项目，8 人协作。教师发布问题，学生答题、举手和受邀连麦；课堂事件用于实时同步、故障续课和课后回放，结合知识点诊断、二次测验与演示看板呈现课堂效果。

**所有成员直接向 `main` 提交，推送后自动运行 GitHub Actions。**

## 项目状态

[47 项接口](docs/module-handoffs.md)均已实现。教师可建题、开课、发题、查看实时统计和组织二测。学生可答题、举手、连麦、发送文字消息，离开后可在首页打开课堂回放。

[功能联调记录](docs/test-reports/a-integration-2026-12-31.md)覆盖答题、统计、语音、二测和回放。[H 的系统验收报告](docs/test-reports/h-system-acceptance.md)记录节点切换、故障恢复和备份还原。[双实例复测](docs/test-reports/cluster-retest.md)记录 Docker Compose 双实例 200 人 × 100 轮正式压测达标结果（20,000 份作答 P99 = 664.4 ms、100 次举手 P99 = 166.5 ms、0 掉线、9/9 对账全过）、演示截图及跨网听音记录表。

## 本地运行

环境：Git、JDK 17、Node 24、Docker Compose v2。Maven 使用仓库内的 Wrapper；Windows 使用 Docker Desktop 的 Linux 容器。

### 完整容器环境

在仓库根目录执行：

```powershell
node tools/init-env.mjs
docker compose up -d --build --wait --wait-timeout 240
docker compose ps
```

访问 **https://localhost:8443**，首次需在浏览器确认本机自签名证书。预置账号为 `teacher01`、`student01`，密码分别查看本地 `.env` 的 `SEED_TEACHER_PASSWORD`、`SEED_STUDENT_PASSWORD`。初始化脚本保留已有配置，不重置已有账号的密码。

两个后端实例各自的 Java 堆上限默认为 768 MB，MySQL 默认配置 384 MB InnoDB 缓冲池与 256 MB 重做日志（保持 `innodb_flush_log_at_trx_commit=1` 与 `sync_binlog=1` 完整持久性）。需要调整 JVM 内存时，在本机 `.env` 设置 `CLASSROOM_JAVA_OPTIONS=-Xmx1024m` 等参数，然后用 `docker compose up -d` 重新创建实例。Docker 还需要为数据库、消息队列和堆外内存保留空间。

常用维护命令：

```powershell
docker compose logs --tail 100 app-a app-b
docker compose stop
docker compose start
```

### 本机热更新开发

`JAVA_HOME` 指向 JDK 17。先启动依赖和后端：

```powershell
node tools/init-env.mjs
docker compose -f compose.yml -f compose.dev.yml up -d mysql redis rabbitmq
node tools/run-backend.mjs
```

另开终端启动前端：

```powershell
cd frontend
npm ci
npm run dev
```

访问 **http://127.0.0.1:5173**，Vite 代理 `/api`、`/ws` 到后端 8080。本机启动脚本会为 HTTP 调试调整 Cookie 配置；容器环境保留 HTTPS 与 Secure Cookie。

部署、管理端口、TURN 和故障演示见 [运行与验收](docs/testing.md)。

## 团队协作：直接提交 main

### 获取项目

```powershell
git clone https://github.com/Handsome238/interactive-classroom.git
cd interactive-classroom
```

### 开始开发前

确认工作区干净，再同步代码：

```powershell
git status
git switch main
git pull --rebase origin main
```

`pull --rebase` 会取回队友的最新提交，再把自己尚未推送的提交接在后面，保持提交历史清晰。有未提交的改动时，先提交或按下方说明暂存。

### 完成开发后

先运行“提交前检查”，再检查并提交本次改动：

```powershell
git status
git diff
git add .
git diff --cached
git commit -m "feat(B): 实现题目发布接口"
git pull --rebase origin main
git push origin main
```

提交信息使用 `类型(成员): 内容`，例如 `fix(C): 修复事件补齐`、`test(H): 增加节点失效检查`。类型使用 `feat`、`fix`、`test`、`docs`、`refactor`、`chore`。

如果队友在此期间推送了代码，导致你的 push 被拒绝，再执行 `git pull --rebase origin main`，确认合并后的代码和检查结果，再次 push。**不要向 `main` 强制推送。**

### 出现冲突时

运行 `git status` 查看冲突文件，与相关成员对齐内容，编辑并删除冲突标记后执行：

```powershell
git add 已解决的冲突文件
git rebase --continue
```

所有冲突处理完后，重新运行受影响的检查再推送。需要取消本次 rebase 时，执行 `git rebase --abort`。

### 改到一半，需要先同步代码

```powershell
git stash push -u -m "临时保存开发内容"
git pull --rebase origin main
git stash pop
```

`stash pop` 出现冲突时，修改文件后用 `git add` 标记解决，继续正常开发；这里不执行 `git rebase --continue`。

### 协作约定

- 修改自己的模块；公共类型、数据库、接口、路由或依赖的变更，先与受影响成员对齐。
- 每次提交聚焦一项改动，提交前检查 `git diff --cached`。`.env`、依赖目录和构建输出已忽略。
- 不重写已经推送的历史；回退错误提交使用 `git revert 提交号`。
- 推送后查看 Actions。检查失败由该次提交者优先修复；`compose-smoke` 被跳过时，先处理前面的构建测试错误。

## 提交前检查

Windows，在仓库根目录运行：

```powershell
powershell -ExecutionPolicy Bypass -File tools/check.ps1
```

macOS/Linux：

```bash
sh tools/check.sh
```

检查包含接口清单、后端测试与打包、前端类型一致性、构建和测试。修改数据库或事务逻辑时，启动 Docker 后额外运行：

```powershell
cd backend
.\mvnw.cmd -B -ntp -Pintegration verify
```

GitHub Actions 还会执行真实 MySQL 集成和双实例登录检查。排查失败时，在 **Actions → 对应运行 → 失败步骤** 查看日志，也可下载 `backend-test-reports` 查看测试报告。

## A—H 分工

| 成员 | 负责内容 | 主要配合对象 |
|---|---|---|
| A | 架构、权限、共享会话、课堂与成员、公共事务组件、数据库规范 | B、C、H |
| B | 题目版本、轮次发布与截止、唯一作答、统计与缓存 | A、E、F |
| C | WebSocket、Outbox 发布器、消息扇出、游标补齐、限流与背压 | A、D、F、H |
| D | 举手队列、点名、通话状态、WebRTC/TURN、文字替代 | C、E、F |
| E | 教师端页面与交互 | B、D、G |
| F | 学生端、共享前端请求与实时通信层 | B、C、D |
| G | 知识点、诊断、配对二次测验、快照与回放 | B、C、E |
| H | Compose、指标看板、压测、故障演示、验收报告 | 全组 |

## 工程结构与开发规则

Java 17 / Spring Boot 3、Vue 3 / TypeScript / Vite、MySQL、Redis、RabbitMQ。后端按领域分包，同一构建产物运行两个实例；前端共用请求层和实时协议。

```text
backend/src/main/java/edu/classroom/
  identity/ classroom/      A：身份、课堂、成员
  question/ answer/         B：题库、轮次、作答、统计
  realtime/                C：实时通信与可靠恢复
  interaction/             D：举手、通话、文字、信令
  knowledge/ replay/       G：知识点、诊断、回放
  observability/           H：看板与观测
  shared/ infrastructure/  公共组件与基础设施
backend/src/main/resources/db/migration/
frontend/src/
  features/teacher/        E：教师端
  features/student/        F：学生端
  features/replay/         G 与 E/F：回放页面
  shared/                  请求层、生成类型、实时协议
infra/                     代理配置与镜像摘要
docs/                      设计、接口、交接与验收文档
tools/                     启动、检查与故障脚本
```

1. **接口同步更新。** 以 [OpenAPI](docs/spec/openapi.json) 和 [接口文档](docs/spec/interface-spec.docx) 为准。修改接口时同步实现、调用方和测试；在 `frontend` 执行 `npm run api:generate`，不手改生成类型。
2. **权限与响应统一。** 身份从服务端会话读取，成功和错误使用公共响应结构，错误保留真实 HTTP 状态。
3. **写入保持一致。** 业务事务先锁课堂，锁内校验状态与权限，业务、事件和 Outbox 一起提交；网络重试沿用原幂等键。
4. **数据库通过迁移更新。** 不修改已执行的迁移，不自行改公共表名和字段。编号与表所有权见 [数据库规则](docs/database.md)。
5. **序号与配置保持统一。** 事件序号传十进制字符串、前端用 `BigInt`；API 前缀、Cookie、端口与依赖由公共配置管理，密码只留在本地环境文件。

详细设计见 [架构与公共组件](docs/architecture.md)、[完整项目计划书](docs/spec/project-plan.docx)。
