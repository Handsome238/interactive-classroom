# 在线互动课堂系统

分布式实时系统课程项目，8 人协作。教师发布问题，学生答题、举手和受邀连麦；课堂事件同时服务实时同步、故障续课和课后回放。升级功能为可解释的知识点诊断、教师确认的二次测验和只读演示看板。

**所有成员直接向 `main` 分支提交。不要求个人分支或 Pull Request。** 协作步骤见下文，推送后自动运行 GitHub Actions。

## 先看当前完成范围

本仓库是按计划书与接口文档建立的开发基线，可以开始分工开发。

- 已有：Spring Boot 后端、Vue 教师/学生入口、真实登录与退出、MySQL 共享会话、CSRF 和来源检查、固定 8 小时会话、统一响应与错误、数据库迁移、课堂写锁、事务内事件与 Outbox 追加、幂等执行组件、生成的前端接口类型。
- 已有：双后端 Compose、Nginx HTTPS 与 WebSocket 代理、MySQL/Redis/RabbitMQ、可选 TURN、测试入口和 `main` 自动检查。
- 待各成员完成：课堂业务控制器、题库、答题统计、实时推送/恢复、举手连麦、回放诊断及完整业务页面。登录后的工作区目前只提供入口，不展示模拟课堂数据。

当前真正实现的业务端点为 **API-01～04**。全部 47 项接口的负责人、源码位置与状态见 [模块交接表](docs/module-handoffs.md)。数据库表和模块目录已经准备好，不代表对应业务已经实现。

## 技术与架构

Java 17、Spring Boot 3.5.16、Maven Wrapper 3.9.16；Vue 3、TypeScript、Vite；MySQL 8.4、Redis 7.4、RabbitMQ、Nginx、Docker Compose。Node 使用 24.13.0 或兼容的 Node 24 补丁版。后端依赖由 Maven 管理，前端精确版本见 `package.json` 与 `package-lock.json`，容器由 [镜像摘要](infra/images.lock.json) 固定。

```mermaid
flowchart LR
  Browser[教师与学生浏览器] --> Nginx[Nginx HTTPS / WSS]
  Nginx --> A[app-a]
  Nginx --> B[app-b]
  A --> DB[(MySQL：会话、业务、事件、Outbox)]
  B --> DB
  A --> Redis[(Redis：缓存、在线状态、限流)]
  B --> Redis
  A <--> MQ[RabbitMQ：跨实例通知]
  B <--> MQ
  Browser -.音频.-> TURN[coturn]
```

后端采用一个 Spring Boot 工程按领域分包，同一产物运行两个实例。不要各自新建独立后端工程。两端共享数据库事实；RabbitMQ 通知可以重复，客户端恢复依据事件日志。具体事务调用顺序见 [架构与开发约定](docs/architecture.md)。

```text
backend/                      Java 后端与 Maven Wrapper
  src/main/java/edu/classroom/
    identity/ classroom/      A：身份、课堂、成员
    question/ answer/         B：题库、轮次、作答、统计
    realtime/                 C：WebSocket、Outbox 发布、恢复
    interaction/              D：举手、通话、文字、信令
    knowledge/ replay/        G：知识点、诊断、回放
    observability/            H：看板与观测
    shared/ infrastructure/   A 维护公共基础，相关成员协同修改
  src/main/resources/db/migration/
frontend/src/
  features/teacher/           E：教师端
  features/student/           F：学生端
  features/replay/            G 与 E/F：回放页面
  shared/api/                共享 HTTP 层与自动生成的类型
  shared/realtime/           C/F：实时协议与游标
infra/                       代理与镜像锁定
docs/spec/                   项目计划、接口 Word 与 OpenAPI
tools/                       初始化、检查、启动与故障脚本
.github/workflows/ci.yml      main 推送自动检查
```

## 第一次运行

### 方式一：完整容器环境

安装 Git、Node 24 和带 Compose v2 的 Docker；Windows 使用 Docker Desktop 的 Linux 容器。以下命令在仓库根目录执行：

```powershell
node tools/init-env.mjs
docker compose up -d --build --wait --wait-timeout 240
docker compose ps
```

打开 **https://localhost:8443**。首次使用本地自动生成的自签名证书，浏览器需要确认该本机证书。服务器部署应替换为域名对应的证书，同时修改 `.env` 的 `APP_ALLOWED_ORIGINS`。生产入口始终使用 HTTPS，SID Cookie 带 `Secure`、`HttpOnly`、`SameSite=Strict`。

预置账号为 `teacher01`、`student01`。各自密码由初始化脚本随机生成，分别查看本地 `.env` 中的 `SEED_TEACHER_PASSWORD`、`SEED_STUDENT_PASSWORD`。脚本保留已有 `.env`，不会重置密码；后端也不会覆盖已存在账号的密码。

```powershell
docker compose logs --tail 100 app-a app-b
docker compose stop
docker compose start
```

普通停止保留数据库和消息数据卷。不要用删除数据卷来解决迁移错误；先检查日志和新增迁移。

### 方式二：本机热更新开发

安装 JDK 17；`JAVA_HOME` 指向 JDK 17。Maven 无须单独安装。先启动依赖容器：

```powershell
node tools/init-env.mjs
docker compose -f compose.yml -f compose.dev.yml up -d mysql redis rabbitmq
node tools/run-backend.mjs
```

另开终端运行前端：

```powershell
cd frontend
npm ci
npm run dev
```

打开 **http://127.0.0.1:5173**。Vite 将 `/api` 与 `/ws` 转发到本机 8080。`run-backend.mjs` 读取 `.env`，仅为这个本机 HTTP 启动进程关闭 Cookie 的 `Secure`；容器配置仍保持开启。不要把后端独立端口用作浏览器业务入口。

管理端口：本机开发 8081；容器 app-a 为 127.0.0.1:18091，app-b 为 127.0.0.1:18092。使用 `.env` 的独立管理账号进行 HTTP Basic 鉴权。Nginx 不转发 `/actuator`，前端也不保存管理凭证。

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

成员名字可直接替换 A—H。任务按接口和模块完成条件推进，不设置周数或时间线。

## 直接提交到 main 的规则

### 第一次获取项目

```powershell
git clone https://github.com/你的账号/仓库名.git
cd 仓库名
git switch main
```

仓库创建者邀请其他成员成为有 Write 权限的协作者，并保持 `main` 可直接推送。无需设置“必须通过 PR 才能合并”。

### 每次提交的固定步骤

1. 开始改动前执行 `git pull --ff-only origin main`。确认工作区没有未处理的改动。
2. 修改自己负责的模块。涉及公共类型、数据库、契约、路由或依赖时，先在团队沟通渠道说明修改点和受影响的成员，避免同时改同一处。
3. 运行下文的提交前检查。一个提交只完成一件明确的事，不提交无法编译的中间状态。
4. 用 `git status` 和 `git diff` 检查，再添加本次涉及的文件。不要直接把本地密码、日志、构建产物或 IDE 文件提交。
5. 提交后再次同步 `main`，最后推送。有人刚刚推送导致被拒绝时，重复同步步骤。

```powershell
git add backend/src/main/java/edu/classroom/classroom
git add backend/src/test
git commit -m "feat(A): 实现课堂创建与成员加入"
git pull --rebase origin main
git push origin main
```

若 rebase 出现冲突，打开冲突文件，与相关成员确认应保留的逻辑，修改后执行：

```powershell
git add 具体冲突文件
git rebase --continue
```

冲突处理后重新运行受影响的检查。需要退出本次变基时使用 `git rebase --abort`，回到变基前继续处理。**禁止向 `main` 强制推送，禁止直接覆盖队友的整份文件。** 回退已推送的错误提交使用 `git revert 提交号`，通过新的提交保留记录。

提交信息统一使用 `类型(成员): 内容`，例如 `feat(B): 增加轮次发布`、`fix(C): 修复空事件批次游标`、`test(H): 增加节点失效检查`、`docs(A): 更新课堂接口说明`。类型使用 `feat`、`fix`、`test`、`docs`、`refactor`、`chore`。

推送后查看 GitHub 的 Actions。检查失败由该次提交者优先修复并推送；其他成员同步前先查看失败原因，避免把失败状态当作可联调版本。

### 提交前检查

Windows，在项目根目录：

```powershell
powershell -ExecutionPolicy Bypass -File tools/check.ps1
```

macOS/Linux：

```bash
sh tools/check.sh
```

这些检查包含接口清单、后端测试与打包、前端契约类型一致性、类型检查、构建和测试。修改数据库或事务机制时，额外启动 Docker 并运行真实 MySQL 测试：

```powershell
cd backend
.\mvnw.cmd -B -ntp -Pintegration verify
```

GitHub Actions 自动执行真实 MySQL 集成测试，并构建双实例容器，检查“在 A 获取 CSRF、在 B 登录、A/B 读取身份、A 退出后 B 失效”。当前环境未实现的课堂功能不计入该冒烟检查。

## 全组统一的开发规则

1. **接口先对齐。** HTTP 以 [OpenAPI](docs/spec/openapi.json) 为机器契约，业务与 WebSocket 规则见 [接口文档](docs/spec/interface-spec.docx)。修改接口要在同一提交更新契约、调用方类型、示例和测试。执行 `cd frontend; npm run api:generate` 更新类型，不手改 `generated.ts`。
2. **响应一致。** 成功返回 `code/data/requestId/serverTime`；失败返回真实 HTTP 状态和统一错误结构。不得用 `200 + success:false`。未实现的接口不返回伪造成功。
3. **角色与权限在后端判断。** 使用 `CurrentUser` 和 `RoomAccess`，不能相信请求中的角色或课堂归属。学生读不到他人答案，答案公布前不能读到标准答案。
4. **业务写事务先锁课堂。** 调用顺序为权限初查、事务开始、`ClassroomWriter.lock`、锁内重查权限与状态、幂等处理、业务写入、`EventAppender.append`、事务提交。控制器在事务服务返回后响应；不得先回成功再存数据库。
5. **重试保持原键。** 除登录与退出外，写接口携带 `Idempotency-Key`。前端保留一次逻辑请求的键和请求体；后端使用共享幂等组件。答案还必须使用数据库唯一约束，并优先返回已有成功答案。
6. **序号用字符串。** `roomSeq` 等经 API 以十进制字符串传输，前端用 `BigInt`。隐藏事件仍推进扫描上界；不要用数组长度或最大可见序号代替游标。
7. **数据库只用迁移变更。** 不使用 JPA 自动改表，不修改已执行迁移。编号与公共表所有权见 [数据库规则](docs/database.md)。开发数据通过脚本或测试夹具生成，真实学生数据不入库提交。
8. **共用配置与依赖。** 不各自修改数据库名、API 前缀、Cookie 名称或端口。新增依赖说明用途；前端同步提交 lock 文件。密码放 `.env`，浏览器端不得使用管理、数据库或 TURN 共享密钥。
9. **完成要能验证。** 提交业务实现时附测试；接口状态只在权限、异常和主要流程验证通过后改为完成。性能数字以实测报告为准。

## 资料与后续入口

- [完整项目计划书](docs/spec/project-plan.docx)
- [完整接口文档](docs/spec/interface-spec.docx)
- [架构与公共组件使用](docs/architecture.md)
- [模块交接表与 47 项接口清单](docs/module-handoffs.md)
- [数据库迁移规则](docs/database.md)
- [运行、故障演示和验收](docs/testing.md)

## A 成员首次上传到 GitHub

本地工作目录已初始化 `main`，还没有绑定远端；若使用源码压缩包，先初始化 Git。先在 GitHub 创建空仓库，避免额外生成另一份 README。把以下远端地址替换为你自己的：

```powershell
git init -b main
git status
git add .
git update-index --chmod=+x backend/mvnw tools/check.sh
git diff --cached --stat
git commit -m "chore(A): 初始化项目架构与协作规范"
git remote add origin https://github.com/你的账号/仓库名.git
git push -u origin main
```

`.env`、本地制作文件、`target`、`node_modules` 等已被忽略。原有交付文件保留在本机，仓库只收录 `docs/spec` 中的正式副本。
