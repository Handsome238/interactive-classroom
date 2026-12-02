# A 成员开发暂停记录

暂停日期：2026-12-03。用户要求明天继续，所有工作保留为 `main` 上的本地提交，**未 push**。远端基点为 `f48413d`。

## 已完成

- A 的 API-01～04、API-12～22 已实现：身份与共享会话、课堂创建/查询/修改、开课结课、成员管理、当前一致性快照。
- 课堂/成员写入遵守写锁、幂等、版本与权限规则，业务、事件和 Outbox 同事务提交；结课、离开和移出包含互动清理。
- 42 项后端测试通过：12 项单元/会话测试，30 项真实 MySQL 集成测试，包含两个独立 Spring/Tomcat 实例的实际 HTTP 联调。
- 前端类型同步、构建及 6 项测试通过；3 种实际快照输出通过 OpenAPI JSON Schema 验证；47 项接口索引和 Compose 配置检查通过。
- 新增 Compose 业务验收脚本并接入 CI；接口状态、README、架构和交接说明已更新。

## 继续时的起点

1. 运行 `git status` 和 `git log --oneline origin/main..HEAD`，确认本地提交和工作区状态；继续保留“不 push”的约定。
2. 最后复查 `git diff origin/main...HEAD` 与 [A 成员交接说明](a-member-handoff.md)，重点检查后续成员的接入边界和文档链接。
3. 如仍需交付 ZIP，重新生成被忽略的 `artifacts/online-classroom-starter.zip`；旧 ZIP 仍是 A 业务实现前的版本，不能作为本次最新代码交付。
4. Compose/Nginx/TLS 实际启动与新 Python 冒烟脚本的容器内验收尚待后续运行。已验证的是本机真实 MySQL、两应用实例及脚本语法；本次没有推送来触发 GitHub Actions。

完整测试记录见 [A 模块验证记录](test-reports/a-member-verification.md)。C 的 WebSocket/Outbox、B/D 的业务入口、G 的历史回放等继续由对应成员完成。

## 本机临时验证材料

临时 MySQL 工具、测试库及分批运行日志在被忽略的 `.document-build` 内。JUnit 启动的两个 HTTP 服务器已随测试关闭，暂停时关闭临时 MySQL 进程。临时配置文件中的密码不进入 Git。再次需要 MySQL 验证时，优先使用 Docker 或按 [运行与验收](testing.md) 连接专用 `classroom_it` 测试库。
