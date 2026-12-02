# classroom

负责人：A。

课堂生命周期、成员管理；复用 RoomAccess 和课堂写锁。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.classroom`，按 `api`、`application`、`domain`、`persistence` 分层；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
