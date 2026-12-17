import { beforeEach, expect, it, vi } from 'vitest'
import { ApiFailure } from '../../../shared/api/client'
import type { Member, Room, Snapshot } from '../api/requests'

const api = vi.hoisted(() => ({
  readSnapshot: vi.fn(),
  startRoom: vi.fn(),
  endRoom: vi.fn(),
  updateRoom: vi.fn(),
  kickMember: vi.fn(),
  listMembers: vi.fn(),
}))

vi.mock('../api/requests', () => api)

import { createRoomConsoleStore } from './room-console'

function room(overrides: Partial<Room> = {}): Room {
  return {
    roomId: 'room-1',
    title: '数据库事务',
    ownerId: 'teacher-1',
    state: 'CREATED',
    version: 1,
    capacity: 30,
    joinCode: '123456',
    createdAt: '2026-12-05T08:00:00.000Z',
    endedAt: null,
    ...overrides,
  }
}

function snapshot(overrides: Partial<Snapshot> = {}): Snapshot {
  return {
    room: room(),
    throughSeq: '0',
    activeRound: null,
    myAnswer: null,
    statistics: null,
    hands: [],
    activeCall: null,
    recentMessages: [],
    generatedAt: '2026-12-05T08:00:00.000Z',
    ...overrides,
  }
}

function member(userId: string, state: Member['membershipState'] = 'JOINED', online = true): Member {
  return {
    user: { userId, displayName: `学生 ${userId}`, role: 'STUDENT' },
    membershipState: state,
    online,
    presenceObservedAt: '2026-12-05T08:00:05.000Z',
    joinedAt: '2026-12-05T08:00:03.000Z',
  }
}

beforeEach(() => {
  vi.clearAllMocks()
})

it('首屏同时安装课堂与快照序号', async () => {
  api.readSnapshot.mockResolvedValue(snapshot({ throughSeq: '7', room: room({ version: 2 }) }))
  const store = createRoomConsoleStore('room-1')
  await store.load()
  expect(store.room.value?.version).toBe(2)
  expect(store.throughSeq.value).toBe('7')
  expect(store.error.value).toBe('')
})

it('开始课堂携带当前 expectedVersion 并更新状态', async () => {
  api.readSnapshot.mockResolvedValueOnce(snapshot()).mockResolvedValueOnce(snapshot({
    throughSeq:'12', room:room({state:'RUNNING',version:2})
  }))
  api.startRoom.mockResolvedValue(room({ state: 'RUNNING', version: 2 }))
  const store = createRoomConsoleStore('room-1')
  await store.load()

  expect(await store.start()).toBe('ok')
  expect(api.startRoom).toHaveBeenCalledWith('room-1', 1, expect.any(String))
  expect(store.room.value?.state).toBe('RUNNING')
  expect(store.throughSeq.value).toBe('12')
  expect(store.busy.value).toBe('')
})

it('版本冲突时重读课堂并提示教师重新确认，不自动重试', async () => {
  api.readSnapshot.mockResolvedValueOnce(snapshot()).mockResolvedValueOnce(snapshot({room: room({state:'RUNNING', version:2}), throughSeq:'8'}))
  api.startRoom.mockRejectedValue(new ApiFailure(409, 'VERSION_CONFLICT', '版本落后'))
  const store = createRoomConsoleStore('room-1')
  await store.load()

  expect(await store.start()).toBe('stale')
  expect(api.startRoom).toHaveBeenCalledTimes(1)
  expect(api.readSnapshot).toHaveBeenCalledTimes(2)
  expect(store.stale.value).toMatchObject({ label: '开始课堂', version: 2, state: '进行中' })
  expect(store.room.value?.state).toBe('RUNNING')
})

it('结束课堂成功后状态更新为 ENDED', async () => {
  api.readSnapshot.mockResolvedValue(snapshot({room: room({state:'RUNNING', version:3})}))
  api.endRoom.mockResolvedValue(room({ state: 'ENDED', version: 4, endedAt: '2026-12-05T08:10:00.000Z' }))
  const store = createRoomConsoleStore('room-1')
  await store.load()

  expect(await store.end()).toBe('ok')
  expect(api.endRoom).toHaveBeenCalledWith('room-1', 3, expect.any(String))
  expect(store.room.value?.state).toBe('ENDED')
})

it('修改课堂信息携带标题与容量，容量被拒时给出明确提示', async () => {
  api.readSnapshot.mockResolvedValue(snapshot())
  api.updateRoom.mockRejectedValue(new ApiFailure(409, 'ROOM_STATE_INVALID', '状态不允许'))
  const store = createRoomConsoleStore('room-1')
  await store.load()

  expect(await store.rename({ title: '事务与幂等', capacity: 8 })).toBe('failed')
  expect(api.updateRoom).toHaveBeenCalledWith(
    'room-1',
    { expectedVersion: 1, title: '事务与幂等', capacity: 8 },
    expect.any(String),
  )
  expect(store.error.value).toContain('容量')
})

it('成员分页按 userId 去重', async () => {
  api.listMembers
    .mockResolvedValueOnce({ items: [member('a'), member('b')], nextCursor: 'cursor-2' })
    .mockResolvedValueOnce({ items: [member('b'), member('c', 'LEFT', false)], nextCursor: null })
  const store = createRoomConsoleStore('room-1')

  await store.loadMembers()
  await store.loadMoreMembers()
  expect(store.members.value.map(item => item.user.userId)).toEqual(['a', 'b', 'c'])
  expect(store.hasMoreMembers.value).toBe(false)
  expect(store.joinedCount.value).toBe(2)
  expect(store.onlineCount.value).toBe(2)
})

it('移出学生成功后本地标记为 KICKED', async () => {
  api.listMembers.mockResolvedValueOnce({ items: [member('a')], nextCursor: null })
  api.kickMember.mockResolvedValue({})
  const store = createRoomConsoleStore('room-1')
  await store.loadMembers()

  expect(await store.kick('a', '重复刷屏')).toBe(true)
  expect(api.kickMember).toHaveBeenCalledWith('room-1', 'a', '重复刷屏', expect.any(String))
  expect(store.members.value[0]?.membershipState).toBe('KICKED')
  expect(store.members.value[0]?.online).toBe(false)
})

it('移出原因不能为空，未填原因时不发请求', async () => {
  const store = createRoomConsoleStore('room-1')
  expect(await store.kick('a', '   ')).toBe(false)
  expect(api.kickMember).not.toHaveBeenCalled()
  expect(store.membersError.value).toContain('移出原因')
})

it('会话失效时标记重新登录', async () => {
  api.readSnapshot.mockRejectedValue(new ApiFailure(401, 'AUTH_REQUIRED', '会话已失效'))
  const store = createRoomConsoleStore('room-1')
  await store.load()
  expect(store.sessionExpired.value).toBe(true)
  expect(store.error.value).toContain('重新登录')
})

it('翻页前已有全班点名名单，翻页不改变总人数', async () => {
  const all = Array.from({length:25}, (_, i) => member(String(i + 1)))
  api.listMembers.mockResolvedValueOnce({items:all.slice(0,20), nextCursor:'more'})
    .mockResolvedValueOnce({items:all.slice(20), nextCursor:null})
  const store = createRoomConsoleStore('room-1')
  await store.loadMembers()
  expect(store.visibleMembers.value).toHaveLength(20)
  expect(store.members.value[24]?.user.userId).toBe('25')
  expect(store.joinedCount.value).toBe(25)
  store.loadMoreMembers()
  expect(store.visibleMembers.value).toHaveLength(25)
  expect(store.joinedCount.value).toBe(25)
})

it('旧快照不能让已结束的课堂重新开放', () => {
  const store = createRoomConsoleStore('room-1')
  store.installSnapshot(snapshot({room:room({state:'ENDED',version:4}),throughSeq:'9007199254740993'}))
  store.installSnapshot(snapshot({room:room({state:'RUNNING',version:3}),throughSeq:'9007199254740992'}))
  expect(store.room.value?.state).toBe('ENDED')
})
