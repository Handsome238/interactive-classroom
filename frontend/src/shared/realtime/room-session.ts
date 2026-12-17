import { ref, shallowRef, type Ref, type ShallowRef } from 'vue'
import type { components } from '../api/generated'
import { connectRoom, type ConnectionState, type IncomingSignal, type RtcSignal } from './room-connection'
import type { RoomEvent } from './protocol'

type Snapshot = components['schemas']['Snapshot']

/**
 * 一个课堂页面只建立一条 `/ws/v1` 连接。答题区与举手/连麦面板共用同一份快照、
 * 同一把游标和同一次重连，避免两套连接各自退避导致状态错位。
 *
 * 连接所有权在页面层：页面创建会话，面板通过 `session` 属性接入。教师工作台
 * 不传会话时，面板沿用自己建连的旧行为。
 */
export type RoomSession = {
  readonly state: Ref<ConnectionState>
  readonly instanceId: Ref<string>
  readonly snapshot: ShallowRef<Snapshot | null>
  /** 订阅完整快照；订阅时若已有快照会立即回调一次。 */
  onSnapshot(listener: (snapshot: Snapshot) => void): () => void
  onEvents(listener: (events: RoomEvent[]) => void): () => void
  onSignal(listener: (signal: IncomingSignal) => void): () => void
  onClosed(listener: (code: number) => void): () => void
  send(signal: RtcSignal): boolean
  disconnect(): void
}

function subscribe<T>(listeners: Set<(value: T) => void>, listener: (value: T) => void): () => void {
  listeners.add(listener)
  return () => { listeners.delete(listener) }
}

function each<T>(listeners: Set<(value: T) => void>, value: T): void {
  // 复制一份再遍历：监听器在回调里退订时不会影响本次分发。
  for (const listener of [...listeners]) listener(value)
}

export function createRoomSession(
  roomId: string,
  loadSnapshot: (signal: AbortSignal) => Promise<Snapshot>,
  notice?: (type: 'stats.updated' | 'presence.changed', payload: Record<string, unknown>) => void,
): RoomSession {
  const state = ref<ConnectionState>('connecting')
  const instanceId = ref('')
  const snapshot = shallowRef<Snapshot | null>(null)
  const snapshotListeners = new Set<(snapshot: Snapshot) => void>()
  const eventListeners = new Set<(events: RoomEvent[]) => void>()
  const signalListeners = new Set<(signal: IncomingSignal) => void>()
  const closedListeners = new Set<(code: number) => void>()

  const connection = connectRoom(roomId, {
    loadSnapshot,
    notice,
    snapshot: value => {
      snapshot.value = value
      each(snapshotListeners, value)
    },
    events: batch => each(eventListeners, batch),
    signal: frame => each(signalListeners, frame),
    state: (value, instance) => {
      state.value = value
      if (instance) instanceId.value = instance
    },
    closed: code => each(closedListeners, code),
  })

  return {
    state,
    instanceId,
    snapshot,
    onSnapshot(listener) {
      const off = subscribe(snapshotListeners, listener)
      if (snapshot.value) listener(snapshot.value)
      return off
    },
    onEvents: listener => subscribe(eventListeners, listener),
    onSignal: listener => subscribe(signalListeners, listener),
    onClosed: listener => subscribe(closedListeners, listener),
    send: signal => connection.send(signal),
    disconnect() {
      snapshotListeners.clear()
      eventListeners.clear()
      signalListeners.clear()
      closedListeners.clear()
      connection.disconnect()
    },
  }
}
