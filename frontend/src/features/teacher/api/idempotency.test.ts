import { expect, it } from 'vitest'
import { beginOperation, canonicalize, completeOperation } from './idempotency'

it('相同内容的未完成操作复用同一个键', () => {
  const first = beginOperation('create-room-a', { title: '数据库事务', capacity: 30 })
  const second = beginOperation('create-room-a', { capacity: 30, title: '数据库事务' })
  expect(second.key).toBe(first.key)
})

it('内容变化后生成新键', () => {
  const first = beginOperation('create-room-b', { title: '数据库事务', capacity: 30 })
  const second = beginOperation('create-room-b', { title: '数据库事务', capacity: 31 })
  expect(second.key).not.toBe(first.key)
})

it('成功后完成操作，下一次逻辑操作使用新键', () => {
  const first = beginOperation('start-room-a', { expectedVersion: 1 })
  completeOperation(first)
  const second = beginOperation('start-room-a', { expectedVersion: 1 })
  expect(second.key).not.toBe(first.key)
})

it('完成旧键不会清除同名的其他未完成操作', () => {
  const first = beginOperation('close-round-a', { expectedVersion: 1 })
  const second = beginOperation('close-round-a', { expectedVersion: 2 })
  completeOperation(first)
  expect(beginOperation('close-round-a', { expectedVersion: 2 }).key).toBe(second.key)
})

it('canonicalize 对对象键排序并保留数组顺序', () => {
  expect(canonicalize({ b: 1, a: [2, 1] })).toBe('{"a":[2,1],"b":1}')
  expect(canonicalize({ a: undefined, b: null })).toBe('{"b":null}')
  expect(canonicalize(['x', 'y'])).toBe('["x","y"]')
})
