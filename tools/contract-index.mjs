import { readFileSync } from 'node:fs'
export const specUrl = new URL('../docs/spec/openapi.json', import.meta.url)
export const statusUrl = new URL('../docs/api-status.json', import.meta.url)
export const indexUrl = new URL('../docs/module-handoffs.md', import.meta.url)
export function renderIndex() {
  const spec = JSON.parse(readFileSync(specUrl, 'utf8'))
  const statuses = JSON.parse(readFileSync(statusUrl, 'utf8'))
  const byId = new Map(statuses.map(value => [value.id, value]))
  const rows = []
  for (const [path, methods] of Object.entries(spec.paths)) {
    for (const [method, operation] of Object.entries(methods)) {
      const item = byId.get(operation.operationId)
      if (!item) throw new Error('缺少负责人：' + operation.operationId)
      rows.push(`| ${operation.operationId.replace('_', '-')} | ${method.toUpperCase()} \`${path}\` | ${operation.summary} | ${item.owner} | ${item.status} |`)
    }
  }
  return `# 模块交接与接口状态

本表由 OpenAPI 与 \`docs/api-status.json\` 生成。更新状态后执行 \`node tools/sync-contract-index.mjs\`。接口前缀统一为 \`/api/v1\`。

## 已建立的交接点

- A 已实现 API-01～04、API-12～22：登录、共享会话、课堂与成员管理、生命周期、当前一致性快照；公共事务、联动清理与测试入口见 [A 成员交接说明](a-member-handoff.md)。
- B 已实现 API-07～11、API-23～32：题目不可变版本、轮次状态机与截止竞争、唯一作答与幂等、统计与缓存重建，并实现 C 的统计推送 SPI 与给 G 的作答事实入口；详见 [B 成员交接说明](b-member-handoff.md)。
- C 已完成 Outbox 发布器、RabbitMQ 扇出、2 秒补偿、WebSocket \`/ws/v1\`、事件投影、API-41、背压 \`4408\` 与限流降级，并接入 A 的 \`RoomPresence\` 与撤权关闭；详见 [C 成员交接说明](c-member-handoff.md)。
- D 已实现 API-33～40 与师生共用互动面板，复用 C 的信令转发。语音连接超时后沿用原 \`callId\` 继续文字交流，部署及验收见 [运行与验收](testing.md)。
- E 已完成教师端页面与接口接入。课堂、互动、回放和看板已实测，题库、答题统计和二测仍待 B 交付后联调。详见 [E 教师端交接与验收报告](e-member-handoff.md)。
- F 已完成学生端：共享实时连接、答题与四态提交、待确认恢复、学生端回放页（接入 API-22/41/42/43）；详见 [F 成员交接说明](f-member-handoff.md)。
- G 已完成知识点目录、知识点诊断、二次测验配对比较、历史快照生成与回放定位（API-05/06/42/43/44/45）；快照生成与回放重建共用同一事件→状态函数，详见 [G 成员交接说明](g-member-handoff.md)。
- H 已完成 Compose 双实例环境、健康探针、镜像锁与 CI 框架，并实现 API-46 课堂演示看板与 API-47 端到端观测上报；窗口样本经 Redis 跨实例共享，4 个指标已接入 Micrometer，详见 [H 成员交接说明](h-member-handoff.md)。

A 的 HTTP 与数据库行为、C 的实时基线与 G 的诊断/回放已完成本地测试，并已接入登录限流、WebSocket 退出/到期撤销与成员变更退订。D 使用真实 MySQL 验证关闭一个实例后的互动恢复。F 的学生端已通过契约检查、类型检查、69 项前端测试与生产构建；答题链路因 B 未实现，尚未做端到端验证。完整系统验收随其余业务接入进行。

## HTTP 接口

| 编号 | 方法与路径 | 用途 | 负责人 | 当前状态 |
|---|---|---|---|---|
${rows.join('\n')}

## 跨成员完成条件

1. A/B/C：业务、幂等结果、事件与 Outbox 同事务；失败回滚不留下事件序号。
2. A/D：结束课堂、离开、移出必须清理当前轮次/等待项/活动互动，并依规则追加对应事件。
3. B/E/F：首次正式答案生效，超时待确认使用原键查询与重试，教师统计能核对已提交序号。
4. C/F：空可见事件也推进扫描上界；有缺口则补齐；完整处理批次后再 ack。
5. C/D：信令来源与接收者由后端授权，过期协商丢弃；音频不进入事件日志。
6. B/G/E：诊断只用已公布轮次，未答不算错，二次测验按共同作答学生配对。
7. G/E/F：历史公布前看不到标准答案；回放重建结果与同序号快照一致。
8. H/全组：基础检查、MySQL 集成、双实例联调通过后，按计划书收集性能与恢复证据。
`
}

