import { beforeEach, expect, it, vi } from 'vitest'
import { ApiFailure } from '../../../shared/api/client'
import type { Room } from '../api/requests'

const api = vi.hoisted(() => ({ listMyRooms: vi.fn(), createRoom: vi.fn() }))

vi.mock('../api/requests', () => ({ listMyRooms: api.listMyRooms, createRoom: api.createRoom }))

import { createRoomsStore } from './rooms'

function room(roomId: string, state: Room['state'] = 'CREATED'): Room {
  return {
    roomId,
    title: `课堂 ${roomId}`,
    ownerId: 'teacher-1',
    state,
    version: 1,
    capacity: 200,
    joinCode: '123456',
    createdAt: '2026-12-05T08:00:00.000Z',
    endedAt: null,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
})

it('加载第一页并记录下一页游标', async () => {
  api.listMyRooms.mockResolvedValueOnce({ items: [room('a'), room('b', 'RUNNING')], nextCursor: 'cursor-2' })
  const store = createRoomsStore()
  await store.load()
  expect(store.rooms.value.map(item => item.roomId)).toEqual(['a', 'b'])
  expect(store.hasMore.value).toBe(true)
  expect(store.loaded.value).toBe(true)
  expect(store.runningCount.value).toBe(1)
})

it('加载更多时按 roomId 去重并更新游标', async () => {
  api.listMyRooms
    .mockResolvedValueOnce({ items: [room('a'), room('b')], nextCursor: 'cursor-2' })
    .mockResolvedValueOnce({ items: [room('b'), room('c')], nextCursor: null })
  const store = createRoomsStore()
  await store.load()
  await store.loadMore()
  expect(store.rooms.value.map(item => item.roomId)).toEqual(['a', 'b', 'c'])
  expect(store.hasMore.value).toBe(false)
})

it('新建课堂后插入列表头部并清除未完成操作', async () => {
  api.createRoom.mockResolvedValueOnce(room('new-room'))
  const store = createRoomsStore()
  const created = await store.create({ title: '事务与幂等', capacity: 30 })
  expect(created?.roomId).toBe('new-room')
  expect(store.rooms.value[0]?.roomId).toBe('new-room')
  expect(typeof api.createRoom.mock.calls[0]?.[1]).toBe('string')
})

it('幂等重放返回同一课堂时列表不出现重复行', async () => {
  api.createRoom.mockResolvedValueOnce(room('replayed-room')).mockResolvedValueOnce(room('replayed-room'))
  const store = createRoomsStore()
  await store.create({ title: '重复重试课堂', capacity: 30 })
  await store.create({ title: '重复重试课堂', capacity: 30 })
  expect(store.rooms.value.map(item => item.roomId)).toEqual(['replayed-room'])
})

it('建课失败后保留同一幂等键，重试不会重复建课', async () => {
  api.createRoom.mockRejectedValue(new ApiFailure(503, 'DEPENDENCY_UNAVAILABLE', '依赖不可用'))
  const store = createRoomsStore()
  expect(await store.create({ title: '幂等重试课堂', capacity: 30 })).toBeNull()
  expect(await store.create({ title: '幂等重试课堂', capacity: 30 })).toBeNull()
  const keys = api.createRoom.mock.calls.map(call => call[1])
  expect(keys).toHaveLength(2)
  expect(keys[0]).toBe(keys[1])
  expect(store.error.value).toContain('存储服务暂时不可用')
})

it('新教师工作台不接收上一位教师的延迟响应', async () => {
  let finish!: (value: unknown) => void
  api.listMyRooms.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
    .mockResolvedValueOnce({items:[room('new')], nextCursor:null})
  const previous = createRoomsStore()
  const late = previous.load()
  const current = createRoomsStore()
  await current.load()
  finish({items:[room('old')], nextCursor:null})
  await late
  expect(current.rooms.value.map(r => r.roomId)).toEqual(['new'])
})
