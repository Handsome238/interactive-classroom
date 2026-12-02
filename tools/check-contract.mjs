import { readFileSync, existsSync } from 'node:fs'
import assert from 'node:assert/strict'
import { renderIndex, indexUrl, statusUrl, specUrl } from './contract-index.mjs'
const spec = JSON.parse(readFileSync(specUrl, 'utf8'))
const statuses = JSON.parse(readFileSync(statusUrl, 'utf8'))
const ids = []
for (const [path, methods] of Object.entries(spec.paths)) {
  assert(path.startsWith('/'), '路径必须从 / 开始')
  for (const [method, op] of Object.entries(methods)) {
    assert(op.operationId && !ids.includes(op.operationId), 'operationId 重复或缺失')
    ids.push(op.operationId)
    assert(op.responses['200'] || op.responses['201'], '缺少成功模型')
    for (const part of path.matchAll(/\{([^}]+)\}/g)) assert(op.parameters.some(p => p.in === 'path' && p.name === part[1] && p.required), '路径参数未声明')
    if (method !== 'get') {
      assert(op.parameters.some(p => p.name === 'X-CSRF-Token' && p.required), '写接口必须声明 CSRF')
      if (!path.startsWith('/auth/')) assert(op.parameters.some(p => p.name === 'Idempotency-Key' && p.required), '业务写接口必须声明幂等键')
    }
  }
}
function checkRefs(value) {
  if (!value || typeof value !== 'object') return
  if ('$ref' in value) {
    assert(value.$ref.startsWith('#/'), '当前契约引用须放在同一个文件中')
    let target = spec
    for (const part of value.$ref.slice(2).split('/')) target = target?.[part.replaceAll('~1', '/').replaceAll('~0', '~')]
    assert(target !== undefined, '失效引用：' + value.$ref)
  }
  Object.values(value).forEach(checkRefs)
}
checkRefs(spec)
assert.equal(new Set(statuses.map(s => s.id)).size, statuses.length, '接口状态条目重复')
assert.deepEqual([...ids].sort(), statuses.map(s => s.id).sort(), '状态清单必须覆盖全部接口')
for (const item of statuses) assert(/^[A-H](\/[A-H])?$/.test(item.owner), '负责人无效')
assert(existsSync(indexUrl) && readFileSync(indexUrl, 'utf8') === renderIndex(), '请运行 node tools/sync-contract-index.mjs 并提交交接表')
console.log(`PASS: ${ids.length} HTTP 接口，引用、写入约定、负责人和交接表一致`)
