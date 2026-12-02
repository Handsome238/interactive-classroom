# 运行与验收

## 当前已配置的检查

| 检查 | 命令 | 验证内容 |
|---|---|---|
| 契约与交接表 | `node tools/check-contract.mjs` | 47 项端点、所有引用解析、模块分工覆盖 |
| 后端基础测试与打包 | `backend/mvnw verify` | 会话轮换、共享存储、固定到期、退出撤销、CSRF、Origin、非法角色字段、JSON 规范化、MySQL 镜像兼容性与摘要一致性 |
| 前端类型与构建 | `npm run build` | Vue/TS 编译和生产静态产物 |
| 前端基础测试 | `npm test` | CSRF/幂等键、网关错误、扫描游标、精确大序号 |
| 契约类型同步 | `npm run api:check` | OpenAPI 重新生成类型后应没有变化 |
| MySQL 集成 | `backend/mvnw -Pintegration verify` | Flyway、事务回滚、并发幂等、唯一约束；需要 Docker |
| 双实例会话 | `python tools/smoke-auth.py` | CSRF 与登录跨实例；退出后另一实例失效 |

Windows 使用 `mvnw.cmd`，macOS/Linux 使用 `./mvnw`。前端命令在 `frontend` 目录运行。仓库根目录的 `tools/check.ps1`/`tools/check.sh` 串联基础检查。

双实例冒烟先执行：

```powershell
node tools/init-env.mjs
docker compose -f compose.yml -f compose.dev.yml up -d --build --wait --wait-timeout 240
python tools/smoke-auth.py
```

`compose.dev.yml` 只向本机开放数据库、消息管理和后端调试端口。正式课堂入口使用基础 `compose.yml`；不要在公网发布调试覆盖配置。

## 节点故障演示入口

```powershell
powershell -File tools/fault-app.ps1 -Instance app-a -Action stop
powershell -File tools/fault-app.ps1 -Instance app-a -Action start
```

脚本仅操作 app-a/app-b，不删除容器数据卷。当前可验证剩余节点继续读取共享 HTTP 会话；完整的课堂续课演示要等 C/F 的 WebSocket 补齐、B 的答案与 G 的快照完成后执行。

## 语音环境

D 接入 RTC 后，设置 `.env` 的 `TURN_EXTERNAL_IP` 为客户端能够访问的主机地址，`TURN_REALM` 与实际域名一致，执行 `docker compose --profile media up -d turn`。开放 3478 TCP/UDP 和 49160～49200 UDP；云主机还需相应安全组和 NAT 配置。

基线 TURN 配置提供 UDP/TCP 中继，`rtc-config` 不能返回未配置的 `turns:` 地址。需要 TLS 中继时由 D/H 配置 TURN 证书和 5349，再更新部署说明与返回地址。共享密钥只留在后端/部署环境，浏览器拿 10 分钟短期凭证。

## 功能与性能验收交接

H 按项目计划书第十章实现压测；此处不预填“已达标”数据。保存代码提交号、硬件/容器配额、网络条件、原始样本、样本量、失败率、P50/P95/P99 和数据库对账结果。

核心场景为 200 名学生集中提交；答案至教师绘制 P99 < 1 秒、举手至提示 P99 < 300 毫秒、节点恢复目标 30 秒。这些是计划目标。端到端耗时用同一测量控制器时钟，不直接相减两台未校准电脑的时间。

必须包括重复提交、截止竞争、提交成功响应丢失、事务提交后通知前宕机、Redis 清空、空可见事件批次、权限撤销、慢客户端和历史公布状态回放。每个业务模块完成后把对应真实场景加入测试，不用空断言或固定响应充数。

## 本次基线的验证记录

构建和基础测试结果记录在交付说明中。真实 MySQL、Compose 与双实例检查由上述命令和 GitHub Actions 执行；未运行的检查不能记作通过。后续成员可以把实际运行证据提交到 `docs/test-reports`，原始大文件和包含敏感数据的日志留在被忽略的 `artifacts` 中。
