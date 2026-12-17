# answer

负责人：B。

轮次、截止竞争、唯一作答、统计与缓存。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.answer`，实现为业务包平铺（与 `classroom`、`knowledge`、`observability`、`replay` 一致），类名按 `Controller`/`Service`/`Repository`/`Models` 区分职责；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
