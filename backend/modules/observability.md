# observability

负责人：H。

只读看板、指标、客户端观测与压测证据。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.observability`，按 `api`、`application`、`domain`、`persistence` 分层；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
