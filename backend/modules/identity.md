# identity

负责人：A。

身份、数据库共享会话与固定角色；已提供四个 auth 接口。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.identity`，按 `api`、`application`、`domain`、`persistence` 分层；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
