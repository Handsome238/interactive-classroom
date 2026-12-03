# A 模块验证记录

日期：2026-12-03。环境：Windows、JDK 17、Maven Wrapper 3.9.16、独立 MySQL Community Server 8.4.13 测试库。数据库通过 Flyway 执行 V001、V101 和 V102；未修改已发布的 V001。

## 后端结果

执行 `mvnw -B -ntp -Pintegration verify` 完整套件，共 **43 项测试通过，0 失败、0 跳过**：12 项单元/会话测试与 31 项真实 MySQL 集成测试。报告位于 `backend/target/surefire-reports` 和 `backend/target/failsafe-reports`。

| 测试类 | 数量 | 验证内容 |
|---|---:|---|
| AuthControllerTest | 5 | 登录与 CSRF 轮换、旧 Cookie 失效、绝对到期、退出、来源与角色字段校验 |
| DatabaseImageTest | 1 | MySQL 镜像解析与固定摘要 |
| CanonicalJsonTest | 2 | 幂等输入规范化 |
| PageCursorTest | 2 | 相同时间的游标、错误及跨范围游标 |
| RoomPresenceTest | 2 | 15 秒心跳边界、错误临时值与 Redis 故障 |
| DatabaseFoundationIT | 3 | Flyway 基线、事务回滚、并发幂等与唯一约束 |
| RoomManagementIT | 8 | 创建/修改、初始快照不变、权限、稳定分页、非法参数、容量和版本、并发创建、事务回滚 |
| MembershipIT | 8 | 重复加入、容量竞争、离开与重入、移出撤权、加入码复用、等待锁后重验权限、成员分页和在线观测 |
| RoomLifecycleIT | 4 | 状态与版本、结课事件顺序、联动清理回滚、并发结课 |
| RoomSnapshotIT | 7 | 权限投影、选项顺序、答案公布、统计空分母、同毫秒发布顺序、私有互动、50 条文字窗口、大序号、并发快照 |
| TwoNodeClassroomIT | 1 | 两个独立 Spring/Tomcat 实例之间的真实 HTTP、CSRF、共享会话、课堂状态与权限撤销 |

并发场景实际包括：18 个同键创建请求只生成 1 个课堂；24 名学生竞争 3 个名额，3 个成功、21 个 ROOM_FULL；12 个结课请求只产生 1 次状态转换。快照测试在读取途中提交课堂更新，验证旧快照仍携带旧序号，后续事件能够补齐新状态。

轮次排序回归测试使用相同的发布时间和与发布顺序相反的 UUID 顺序，先复现旧逻辑选错轮次，再验证快照按 `ROUND_OPENED.roomSeq` 选择最新题目及对应统计。

双实例测试绑定本机随机端口，使用真实 MySQL/JDBC Session，执行完毕后关闭两个服务器。覆盖 A 创建/B 重试、B 加入/A 重试、跨节点修改与开课、快照、离开重入、移出后拒绝旧请求、结课重试，以及 A 退出后 B 返回 401。

## 契约与交接

教师、学生及互动快照的真实输出保存在测试生成的 `backend/target/contract-samples`，按 OpenAPI 的 Snapshot JSON Schema 验证。47 项接口的索引、负责人、状态及引用保持一致。接口路径与字段未变更，前端生成类型沿用原契约。

前端 `npm run api:check`、`npm run build` 和 6 项测试已通过。本次轮次排序修复仅涉及后端读取、数据库索引和测试数据，未变更前端或接口字段。

新增 `tools/smoke-classroom.py`，在现有 Compose 环境中验证 A 的跨实例完整流程；GitHub Actions 已接入此脚本。本次本机验证使用独立 MySQL 和两个应用实例，没有运行 Docker Compose。Compose、Nginx/TLS 和容器启动检查在推送后由现有 CI 执行。

## 后续成员接续

C 接入实际 WebSocket、Outbox 投递和连接撤销；B/D 接入答题及互动入口；G 接入历史快照生成、重放和诊断；E/F 接入业务页面；H 组织性能与故障验收。当前 A 的快照和结课测试已使用这些模块的真实表和契约数据验证交接行为。具体 Java 入口见 [A 成员交接说明](../a-member-handoff.md)。
