import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { connectRoom } from './room-connection'
import type { components } from '../api/generated'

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

function channel(loadSnapshot: () => Promise<unknown>) {
  return connectRoom('room', {
    loadSnapshot: loadSnapshot as () => Promise<components['schemas']['Snapshot']>,
    snapshot: vi.fn(),
    events: vi.fn(),
    signal: vi.fn(),
    state: vi.fn(),
    closed: vi.fn(),
  })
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

describe('room connection', () => {
  it('断线重连按已保存的游标补齐，不再重复拉快照', async () => {
    const loadSnapshot = vi.fn().mockResolvedValue({ throughSeq: '5' })
    const events = vi.fn()
    const connection = connectRoom('room', {
      loadSnapshot: loadSnapshot as never,
      snapshot: vi.fn(),
      events,
      signal: vi.fn(),
      state: vi.fn(),
      closed: vi.fn(),
    })

    await vi.advanceTimersByTimeAsync(0)
    const first = TestSocket.instances[0]
    first.frame('server.hello', { instanceId: 'app-a' })
    expect(first.outbound[0]).toMatchObject({ type: 'subscribe', payload: { afterSeq: '5' } })
    first.frame('subscribed')
    first.frame('events.batch', { fromSeq: '5', throughSeq: '6', headSeq: '6', events: [] })
    expect(events).toHaveBeenCalledWith([])
    expect(first.outbound[1]).toMatchObject({ type: 'ack', payload: { throughSeq: '6' } })

    first.close(1006)
    await vi.advanceTimersByTimeAsync(1000)

    expect(TestSocket.instances).toHaveLength(2)
    expect(loadSnapshot).toHaveBeenCalledTimes(1)
    const second = TestSocket.instances[1]
    second.frame('server.hello', { instanceId: 'app-b' })
    expect(second.outbound[0]).toMatchObject({ type: 'subscribe', payload: { afterSeq: '6' } })

    connection.disconnect()
  })

  it('游标早于保留窗口时退回重新读取快照', async () => {
    const loadSnapshot = vi.fn()
      .mockResolvedValueOnce({ throughSeq: '5' })
      .mockResolvedValueOnce({ throughSeq: '900' })
    const connection = channel(loadSnapshot as never)

    await vi.advanceTimersByTimeAsync(0)
    const first = TestSocket.instances[0]
    first.frame('server.hello')
    first.frame('system.error', { code: 'CURSOR_EXPIRED' })

    await vi.advanceTimersByTimeAsync(1000)
    expect(loadSnapshot).toHaveBeenCalledTimes(2)
    const second = TestSocket.instances[1]
    second.frame('server.hello')
    expect(second.outbound[0]).toMatchObject({ type: 'subscribe', payload: { afterSeq: '900' } })

    connection.disconnect()
  })

  it('服务端要求重新同步（未确认缓冲溢出）时重装快照', async () => {
    const loadSnapshot = vi.fn()
      .mockResolvedValueOnce({ throughSeq: '5' })
      .mockResolvedValueOnce({ throughSeq: '42' })
    const connection = channel(loadSnapshot as never)

    await vi.advanceTimersByTimeAsync(0)
    TestSocket.instances[0].frame('server.hello')
    TestSocket.instances[0].frame('subscribed')
    TestSocket.instances[0].frame('sync.required', { reason: 'BUFFER_OVERFLOW' })

    await vi.advanceTimersByTimeAsync(1000)
    expect(loadSnapshot).toHaveBeenCalledTimes(2)
    const second = TestSocket.instances[1]
    second.frame('server.hello')
    expect(second.outbound[0]).toMatchObject({ type: 'subscribe', payload: { afterSeq: '42' } })

    connection.disconnect()
  })
})
