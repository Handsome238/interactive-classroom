# question

负责人：B。

题库、不可变题目版本。

接口编号及完成状态见 [模块交接表](../../docs/module-handoffs.md)。业务代码放在 `edu.classroom.question`，实现为业务包平铺（与 `classroom`、`knowledge`、`observability`、`replay` 一致），类名按 `Controller`/`Service`/`Repository`/`Models` 区分职责；公共类型放 `shared`，不要复制其他模块的数据库写入逻辑。
