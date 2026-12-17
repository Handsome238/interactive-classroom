import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRoomSession } from './room-session'
import { ApiFailure } from '../api/client'
import type { RoomEvent } from './protocol'

class TestSocket {
  static OPEN = 1
  static instances: TestSocket[] = []
  readyState = 1
  onopen?: () => void
  onmessage?: (event: { data: string }) => void
  onclose?: (event: { code: number }) => void
  outbound: Array<{ type: string; payload: object }> = []

  constructor() {
    TestSocket.instances.push(this)
  }

  send(data: string) {
    this.outbound.push(JSON.parse(data))
  }

  frame(type: string, payload: object = {}) {
    this.onmessage?.({ data: JSON.stringify({ v: 1, roomId: 'room', type, payload }) })
  }

  close(code = 1000) {
    this.readyState = 3
    this.onclose?.({ code })
  }
}

beforeEach(() => {
  vi.useFakeTimers()
  TestSocket.instances = []
  vi.stubGlobal('WebSocket', TestSocket)
  vi.stubGlobal('window', {
    location: { href: 'https://classroom.test/student/rooms/room' },
    setTimeout, clearTimeout, setInterval, clearInterval,
  })
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

function event(roomSeq: string): RoomEvent {
  return { roomSeq, type: 'ROUND_CLOSED', payload: {} } as unknown as RoomEvent
}

describe('room session', () => {
  it('把同一份快照和事件分发给答题区与互动面板，后订阅者收到快照重放', async () => {
    const loadSnapshot = vi.fn().mockResolvedValue({ throughSeq: '5', room: { title: '课堂' } })
    const session = createRoomSession('room', loadSnapshot)

    const early = vi.fn()
    session.onSnapshot(early)

    await vi.advanceTimersByTimeAsync(0)
    expect(early).toHaveBeenCalledWith(expect.objectContaining({ throughSeq: '5' }))

    // 面板在快照之后才挂载，仍应立刻拿到当前快照。
    const late = vi.fn()
    session.onSnapshot(late)
    expect(late).toHaveBeenCalledWith(expect.objectContaining({ throughSeq: '5' }))

    const batchA = vi.fn()
    const batchB = vi.fn()
    session.onEvents(batchA)
    session.onEvents(batchB)

    const socket = TestSocket.instances[0]
    socket.frame('server.hello', { instanceId: 'app-a' })
    socket.frame('subscribed')
    socket.frame('events.batch', { fromSeq: '5', throughSeq: '6', headSeq: '6', events: [event('6')] })

    expect(batchA).toHaveBeenCalledTimes(1)
    expect(batchB).toHaveBeenCalledTimes(1)
    expect(session.state.value).toBe('online')
    expect(session.instanceId.value).toBe('app-a')

    session.disconnect()
  })

  it('退订后不再收到事件，成员离开时以 4403 通知页面退出课堂', async () => {
    const loadSnapshot = vi.fn().mockResolvedValue({ throughSeq: '0' })
    const session = createRoomSession('room', loadSnapshot)
    await vi.advanceTimersByTimeAsync(0)

    const events = vi.fn()
    const off = session.onEvents(events)
    off()

    const socket = TestSocket.instances[0]
    socket.frame('server.hello')
    socket.frame('subscribed')
    socket.frame('events.batch', { fromSeq: '0', throughSeq: '1', headSeq: '1', events: [event('1')] })
    expect(events).not.toHaveBeenCalled()

    const closed = vi.fn()
    session.onClosed(closed)
    socket.frame('unsubscribed')
    expect(closed).toHaveBeenCalledWith(4403)
  })

  it('会话失效时通知 4401，便于页面跳回登录', async () => {
    const loadSnapshot = vi.fn().mockRejectedValue(new ApiFailure(401, 'AUTH_REQUIRED', '请重新登录'))
    const session = createRoomSession('room', loadSnapshot)
    const closed = vi.fn()
    session.onClosed(closed)

    await vi.advanceTimersByTimeAsync(0)
    expect(closed).toHaveBeenCalledWith(4401)
  })
})

it('订阅后分发在线与统计通知，两者不推进事件游标', async () => {
  const notice = vi.fn()
  const session = createRoomSession('room',vi.fn().mockResolvedValue({throughSeq:'5'}),notice)
  await vi.advanceTimersByTimeAsync(0)
  const socket = TestSocket.instances[0]
  socket.frame('presence.changed')
  expect(notice).not.toHaveBeenCalled()
  socket.frame('subscribed')
  socket.frame('stats.updated',{throughSeq:'9'})
  socket.frame('presence.changed',{online:true})
  expect(notice.mock.calls).toEqual([['stats.updated',{throughSeq:'9'}],['presence.changed',{online:true}]])
  socket.frame('events.batch',{fromSeq:'5',throughSeq:'6',headSeq:'6',events:[]})
  expect(socket.outbound.at(-1)?.payload).toEqual({throughSeq:'6'})
  session.disconnect()
})
