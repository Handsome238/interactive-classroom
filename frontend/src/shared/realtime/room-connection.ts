import { ApiFailure } from '../api/client'
import type { components } from '../api/generated'
import { applyBatch, type EventBatch, type RoomEvent, type WireEnvelope } from './protocol'

type Snapshot = components['schemas']['Snapshot']
export type ConnectionState = 'connecting' | 'online' | 'offline'
export type RtcSignal =
  | { type: 'rtc.offer' | 'rtc.answer'; payload: { callId: string; negotiationId: string; sdp: string } }
  | { type: 'rtc.ice'; payload: { callId: string; negotiationId: string; candidate: string; sdpMid: string | null; sdpMLineIndex: number | null } }
export type IncomingSignal = RtcSignal & { msgId: string; senderId: string }

type RoomConnectionCallbacks = {
  loadSnapshot: (signal: AbortSignal) => Promise<Snapshot>
  snapshot: (snapshot: Snapshot) => void
  events: (events: RoomEvent[]) => void
  signal: (signal: IncomingSignal) => void
  state: (state: ConnectionState, instanceId?: string) => void
  closed: (code: number) => void
}

export function connectRoom(roomId: string, callbacks: RoomConnectionCallbacks) {
  let socket: WebSocket | undefined
  let pendingSnapshot: AbortController | undefined
  let retryTimer: number | undefined
  let heartbeat: number | undefined
  let closed = false
  let subscribed = false
  let delay = 500
  let cursor = '0'

  function write(type: string, payload: object, target: string | null = roomId): boolean {
    if (!socket || socket.readyState !== WebSocket.OPEN) return false
    const envelope: WireEnvelope<object> = {
      v: 1, type, msgId: crypto.randomUUID(), replyTo: null, roomId: target,
      sentAt: new Date().toISOString(), payload,
    }
    socket.send(JSON.stringify(envelope))
    return true
  }

  function clearTimers() {
    window.clearTimeout(retryTimer)
    window.clearInterval(heartbeat)
  }

  function stop(code?: number) {
    closed = true
    subscribed = false
    clearTimers()
    pendingSnapshot?.abort()
    socket?.close()
    if (code !== undefined) callbacks.closed(code)
  }

  function retry() {
    if (closed) return
    subscribed = false
    clearTimers()
    callbacks.state('offline')
    retryTimer = window.setTimeout(open, delay + Math.random() * 200)
    delay = Math.min(delay * 2, 5000)
  }

  async function open() {
    if (closed) return
    const controller = new AbortController()
    pendingSnapshot = controller
    try {
      const snapshot = await callbacks.loadSnapshot(controller.signal)
      if (closed) return
      cursor = snapshot.throughSeq
      callbacks.snapshot(snapshot)
    } catch (error) {
      if (controller.signal.aborted) return
      if (error instanceof ApiFailure && [401, 403, 404].includes(error.status)) {
        stop(error.status === 401 ? 4401 : 4403)
        return
      }
      retry()
      return
    } finally {
      if (pendingSnapshot === controller) pendingSnapshot = undefined
    }

    const url = new URL('/ws/v1', window.location.href)
    url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
    const opened = new WebSocket(url)
    socket = opened
    let instanceId: string | undefined
    let lastPong = Date.now()

    opened.onopen = () => {
      heartbeat = window.setInterval(() => {
        if (Date.now() - lastPong > 15000) opened.close(4000, 'heartbeat timeout')
        else write('ping', { clientSendMs: Date.now() }, subscribed ? roomId : null)
      }, 5000)
    }

    opened.onmessage = ({ data }) => {
      if (closed || opened !== socket || typeof data !== 'string') return
      try {
        const frame = JSON.parse(data) as WireEnvelope<Record<string, unknown>>
        if (frame.v !== 1 || !frame.payload) return
        const p = frame.payload
        switch (frame.type) {
          case 'server.hello':
            instanceId = typeof p.instanceId === 'string' ? p.instanceId : undefined
            write('subscribe', { afterSeq: cursor })
            break
          case 'subscribed':
            if (frame.roomId !== roomId) return
            subscribed = true
            delay = 500
            callbacks.state('online', instanceId)
            break
          case 'events.batch':
            if (frame.roomId !== roomId) return
            cursor = applyBatch(cursor, p as unknown as EventBatch, callbacks.events)
            write('ack', { throughSeq: cursor })
            break
          case 'rtc.offer':
          case 'rtc.answer':
          case 'rtc.ice':
            if (frame.roomId === roomId && typeof p.senderId === 'string') {
              callbacks.signal({ type: frame.type, payload: p, msgId: frame.msgId, senderId: p.senderId } as IncomingSignal)
            }
            break
          case 'pong':
            lastPong = Date.now()
            break
          case 'sync.required':
            opened.close(4000, 'snapshot required')
            break
          case 'unsubscribed':
            stop(4403)
            break
          case 'system.error':
            if (p.code === 'AUTH_REQUIRED') stop(4401)
            else if (p.code === 'MEMBER_KICKED' || (!subscribed && p.code === 'FORBIDDEN')) stop(4403)
            else if (!subscribed || p.code === 'CURSOR_EXPIRED' || p.code === 'CURSOR_AHEAD') opened.close(4000, 'subscription failed')
        }
      } catch {
        opened.close(4000, 'invalid event batch')
      }
    }

    opened.onclose = ({ code }) => {
      if (opened !== socket || closed) return
      socket = undefined
      if (code === 4401 || code === 4403) stop(code)
      else retry()
    }
  }

  callbacks.state('connecting')
  void open()
  return {
    send(signal: RtcSignal): boolean {
      return subscribed && write(signal.type, signal.payload)
    },
    disconnect: stop,
  }
}
