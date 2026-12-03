# 数据库规则

## 基线与迁移编号

Flyway 启动时校验并执行迁移。`V001__baseline.sql` 建立全项目共用基线；包含所有业务基础表、会话表、外键和主要并发约束。首次建立后不要修改已执行的文件，字段变化通过新迁移完成。

| 负责人 | 新增迁移编号 | 主要表 |
|---|---|---|
| A | V100～V199 | app_user、classroom、classroom_writer、membership；公共表结构 |
| B | V200～V299 | question、question_version、question_round、round_eligibility、answer |
| C | V300～V399 | room_event、outbox 的运行索引；公共表改动与 A 对齐 |
| D | V400～V499 | hand_raise、voice_call、call_message |
| E | 与 A/B 协同 | 前端不直接改表 |
| F | 与 A/C 协同 | 前端不直接改表 |
| G | V700～V799 | knowledge_point、room_snapshot；诊断与回放需要的索引 |
| H | V800～V899 | 观测相关存储与运行索引；与表负责人对齐 |

**编号按负责人分段时必须允许乱序执行。** 本基线启用 Flyway `out-of-order=true`，允许先合入 V301 再合入 V101；各迁移只能依赖已合入 main 的表结构，不能依赖另一成员尚未提交的迁移。A 维护公共迁移的依赖顺序，并在 MySQL 集成测试中重建空库验证全部迁移的排序结果。不得使用相同编号，也不使用自动修复覆盖校验错误。

采用 `V103__add_classroom_description.sql` 这种文件名，提交说明写清结构变化和兼容方式。若变更依赖高编号迁移，选用高于依赖的全局新编号并先与 A 确认登记，不能只依赖本地执行顺序。后续也可统一改为时间戳编号，但要全组同时更改规则。

当前 A 已使用 **V101__room_membership_lookup_indexes.sql**，新增历史加入码定位和成员分页索引；**V102__published_round_event_lookup.sql** 新增 `room_event(room_id,event_type,room_seq)` 索引，供恢复快照按提交顺序定位最新发布轮次，C 后续迁移保留该索引。V001 保持原样，A 下一条迁移从 V103 起编号。

## 数据约束

- UUID 在数据库采用 ASCII 二进制排序，接口仍传标准 UUID 字符串。
- `classroom_writer.last_seq` 是课堂事件提交顺序的协调点，不使用全局自增主键充当恢复游标。
- 正式答案唯一键为 `(room_id, round_id, user_id)`，并关联冻结名单。
- `question_version` 保存不可变内容；轮次外键引用固定版本。
- `question_round.open_room_id` 生成列保证每课堂最多一个 OPEN 轮次。
- `hand_raise.waiting_user_id` 生成列保证每学生每课堂最多一个 WAITING 项。
- `voice_call.active_room_id` 生成列保证每课堂最多一个活动互动，TEXT 替代同样占用该名额。
- 未结束课堂的 6 位加入码通过生成列唯一；结束课堂历史数据保留。
- 所有业务时间以 UTC 保存和输出；Java `Instant`，API ISO 8601，数据库连接 `connectionTimeZone=UTC`。

表名与字段由基线统一，服务层另外校验角色、题目归属、选项集合、期限与允许的状态流转，不能把数据库外键当作完整授权。

## 本地数据与升级

种子账号仅在 `SEED_ENABLED=true` 时添加，密码从环境变量读取；不会重置已有账号。B/G 的题库示例使用脚本或测试夹具建立，并清楚标记示例数据。

执行迁移前保留需要的数据备份。表结构变更应能同时兼容 app-a/app-b 的部署过程；涉及不可兼容变更时由 H 停止业务入口、升级两个实例再验证，不让新旧状态契约混用。

真实 MySQL 验证命令为 `backend/mvnw -Pintegration verify`。默认由 Testcontainers 启动固定摘要的 MySQL 镜像，也可显式连接专用的 `classroom_it` 测试库，配置见 [运行与验收](testing.md)。H2 只用来验证登录与 HTTP 会话行为，不能代替 MySQL 外键、JSON、生成列和行锁测试。
