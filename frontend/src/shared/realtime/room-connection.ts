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
  notice?: (type: 'stats.updated' | 'presence.changed', payload: Record<string, unknown>) => void
  events: (events: RoomEvent[]) => void
  signal: (signal: IncomingSignal) => void
  state: (state: ConnectionState, instanceId?: string) => void
  closed: (code: number) => void
}

/**
 * 课堂实时连接。恢复策略按计划书 5.6：
 *
 * - 首次进入（或页面刷新后）先读取一致性快照，安装 `throughSeq`，再从该序号订阅；
 * - 断线重连时**按已保存的游标补齐**，不重复拉快照；
 * - 只有游标早于保留窗口（`CURSOR_EXPIRED` / `CURSOR_AHEAD`）、服务端要求重同步
 *   （`sync.required`、`4408`）或批次区间对不上时，才退回重新读取快照。
 */
export function connectRoom(roomId: string, callbacks: RoomConnectionCallbacks) {
  let socket: WebSocket | undefined
  let pendingSnapshot: AbortController | undefined
  let retryTimer: number | undefined
  let heartbeat: number | undefined
  let closed = false
  let subscribed = false
  let delay = 500
  /** 已完整处理的事件序号；断线期间保持不变，重连后作为补齐起点。 */
  let cursor: string | undefined
  /** 下一次建连前是否需要重新读取快照。 */
  let needsSnapshot = true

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

  /** 本地游标不可用：丢给下一次建连重新安装快照。 */
  function markStale() {
    needsSnapshot = true
  }

  async function installSnapshot(): Promise<boolean> {
    const controller = new AbortController()
    pendingSnapshot = controller
    try {
      const snapshot = await callbacks.loadSnapshot(controller.signal)
      if (closed) return false
      cursor = snapshot.throughSeq
      needsSnapshot = false
      callbacks.snapshot(snapshot)
      return true
    } catch (error) {
      if (controller.signal.aborted) return false
      if (error instanceof ApiFailure && [401, 403, 404].includes(error.status)) {
        stop(error.status === 401 ? 4401 : 4403)
        return false
      }
      retry()
      return false
    } finally {
      if (pendingSnapshot === controller) pendingSnapshot = undefined
    }
  }

  async function open() {
    if (closed) return
    if (needsSnapshot || cursor === undefined) {
      if (!(await installSnapshot())) return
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
            write('subscribe', { afterSeq: cursor ?? '0' })
            break
          case 'subscribed':
            if (frame.roomId !== roomId) return
            subscribed = true
            delay = 500
            callbacks.state('online', instanceId)
            break
          case 'stats.updated':
          case 'presence.changed':
            if (frame.roomId === roomId && subscribed) callbacks.notice?.(frame.type, p)
            break
          case 'events.batch':
            if (frame.roomId !== roomId) return
            cursor = applyBatch(cursor ?? '0', p as unknown as EventBatch, callbacks.events)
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
            // 未确认缓冲溢出：本地状态可能已缺事件，只能重装快照。
            markStale()
            opened.close(4000, 'snapshot required')
            break
          case 'unsubscribed':
            stop(4403)
            break
          case 'system.error':
            if (p.code === 'AUTH_REQUIRED') stop(4401)
            else if (p.code === 'MEMBER_KICKED' || (!subscribed && p.code === 'FORBIDDEN')) stop(4403)
            else if (!subscribed || p.code === 'CURSOR_EXPIRED' || p.code === 'CURSOR_AHEAD') {
              // 游标过期/超前或订阅失败都说明本地游标不可用，回到快照。
              markStale()
              opened.close(4000, 'subscription failed')
            }
            break
        }
      } catch {
        markStale()
        opened.close(4000, 'invalid event batch')
      }
    }

    opened.onclose = ({ code }) => {
      if (opened !== socket || closed) return
      socket = undefined
      if (code === 4401 || code === 4403) stop(code)
      else {
        // 4408 表示服务端判定未确认缓冲溢出，必须重新同步。
        if (code === 4408) markStale()
        retry()
      }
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
