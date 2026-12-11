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
  it('loads a fresh snapshot and subscribes from its cursor after losing an app node', async () => {
    const loadSnapshot = vi.fn()
      .mockResolvedValueOnce({ throughSeq: '5' } as components['schemas']['Snapshot'])
      .mockResolvedValueOnce({ throughSeq: '9' } as components['schemas']['Snapshot'])
    const snapshot = vi.fn()
    const state = vi.fn()
    const events = vi.fn()
    const channel = connectRoom('room', { loadSnapshot, snapshot, state, events, signal: vi.fn(), closed: vi.fn() })

    await vi.advanceTimersByTimeAsync(0)
    const original = TestSocket.instances[0]
    original.frame('server.hello', { instanceId: 'app-a' })
    expect(original.outbound[0]).toMatchObject({ type: 'subscribe', payload: { afterSeq: '5' } })
    original.frame('subscribed')
    original.frame('events.batch', { fromSeq: '5', throughSeq: '6', headSeq: '6', events: [] })
    expect(events).toHaveBeenCalledWith([])
    expect(original.outbound[1]).toMatchObject({ type: 'ack', payload: { throughSeq: '6' } })

    original.close(1006)
    expect(state).toHaveBeenLastCalledWith('offline')
    await vi.advanceTimersByTimeAsync(1000)
    const replacement = TestSocket.instances[1]
    replacement.frame('server.hello', { instanceId: 'app-b' })
    replacement.frame('subscribed')
    expect(snapshot).toHaveBeenLastCalledWith({ throughSeq: '9' })
    expect(replacement.outbound[0]).toMatchObject({ type: 'subscribe', payload: { afterSeq: '9' } })
    expect(state).toHaveBeenLastCalledWith('online', 'app-b')

    channel.disconnect()
  })
})
