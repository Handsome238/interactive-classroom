# replay

负责人：G。

快照生成、历史权限投影和事件重放。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.replay`，按 `api`、`application`、`domain`、`persistence` 分层；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
