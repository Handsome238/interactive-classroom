# realtime

负责人：C。

WebSocket、事件游标、跨实例扇出、Outbox 发布器、限流与背压。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.realtime`，按 `api`、`application`、`domain`、`persistence` 分层；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
