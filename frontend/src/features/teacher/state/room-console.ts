import { computed, ref, shallowRef } from 'vue'
import { ApiFailure } from '../../../shared/api/client'
import { isSessionFailure, teacherFailureText } from '../api/errors'
import { beginOperation, completeOperation } from '../api/idempotency'
import { runVersionedWrite } from '../api/versioning'
import {
  endRoom,
  kickMember,
  listMembers,
  readSnapshot,
  startRoom,
  updateRoom,
  type Member,
  type Room,
  type Snapshot,
} from '../api/requests'
import { ROOM_STATE_LABEL } from './labels'

const PAGE_SIZE = 20

export type ConsoleBusy = '' | 'start' | 'end' | 'rename'
export type ActionOutcome = 'ok' | 'stale' | 'failed'
export type StaleNotice = { label: string; version: number; state: string }

/**
 * 单个课堂控制台的状态：课堂本身、一致性快照与成员名单。
 * 所有状态变更都带 expectedVersion；冲突时重读课堂并要求教师重新确认，不自动重试。
 */
export function createRoomConsoleStore(roomId: string) {
  const room = shallowRef<Room | null>(null)
  const snapshot = shallowRef<Snapshot | null>(null)
  const members = shallowRef<Member[]>([])
  const loading = ref(false)
  const membersLoading = ref(false)
  const busy = ref<ConsoleBusy>('')
  const kickingUserId = ref('')
  const error = ref('')
  const membersError = ref('')
  const sessionExpired = ref(false)
  const stale = shallowRef<StaleNotice | null>(null)

  const throughSeq = computed(() => snapshot.value?.throughSeq ?? '0')
  const joinedCount = computed(() => members.value.filter(item => item.membershipState === 'JOINED').length)
  const onlineCount = computed(() => members.value.filter(item => item.membershipState === 'JOINED' && item.online).length)
  const hasMoreMembers = computed(() => members.value.length > visibleCount.value)
  const canRename = computed(() => room.value?.state === 'CREATED')
  const canStart = computed(() => room.value?.state === 'CREATED')
  const canEnd = computed(() => room.value?.state === 'RUNNING')

  function installSnapshot(next: Snapshot) {
    if (next.room.roomId !== roomId || BigInt(next.throughSeq) < BigInt(throughSeq.value)
      || next.room.version < (room.value?.version ?? 0)) return
    room.value = next.room
    snapshot.value = next
    error.value = ''
  }

  async function load(): Promise<void> {
    loading.value = true
    error.value = ''
    try {
      installSnapshot(await readSnapshot(roomId))
    } catch (failure) {
      error.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
    } finally {
      loading.value = false
    }
  }

  async function perform(
    action: 'start' | 'end' | 'rename',
    label: string,
    fingerprint: Record<string, unknown>,
    request: (expectedVersion: number, key: string) => Promise<Room>,
  ): Promise<ActionOutcome> {
    const current = room.value
    if (!current || busy.value) return 'failed'
    busy.value = action
    error.value = ''
    stale.value = null
    const operation = beginOperation(`${action}:${roomId}`, { expectedVersion: current.version, ...fingerprint })
    try {
      const outcome = await runVersionedWrite(() => request(current.version, operation.key), load)
      if (outcome.status === 'ok') {
        completeOperation(operation)
        if (outcome.value.version > (room.value?.version ?? 0)) {
          room.value = outcome.value
          snapshot.value = null
        }
        await load()
        return 'ok'
      }
      completeOperation(operation)
      stale.value = {
        label,
        version: room.value?.version ?? current.version,
        state: room.value ? ROOM_STATE_LABEL[room.value.state] : '未知',
      }
      return 'stale'
    } catch (failure) {
      // 修改课堂信息时 ROOM_STATE_INVALID 还表示容量小于已加入学生数，给教师更直接的提示
      const capacityRejected = action === 'rename' && failure instanceof ApiFailure && failure.code === 'ROOM_STATE_INVALID'
      error.value = capacityRejected ? '课堂已开始，或容量小于已加入学生数，无法保存修改' : teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
      return 'failed'
    } finally {
      busy.value = ''
    }
  }

  function start(): Promise<ActionOutcome> {
    return perform('start', '开始课堂', {}, (version, key) => startRoom(roomId, version, key))
  }

  function end(): Promise<ActionOutcome> {
    return perform('end', '结束课堂', {}, (version, key) => endRoom(roomId, version, key))
  }

  function rename(input: { title: string; capacity: number }): Promise<ActionOutcome> {
    return perform('rename', '保存课堂信息', { title: input.title, capacity: input.capacity }, (version, key) =>
      updateRoom(roomId, { expectedVersion: version, title: input.title, capacity: input.capacity }, key),
    )
  }

  // 原子替换整份名单，点名与计数不能依赖当前显示页。
  let pending = false
  async function loadMembers(): Promise<void> {
    if (membersLoading.value) { pending = true; return }
    membersLoading.value = true
    membersError.value = ''
    try {
      const all = new Map<string, Member>()
      const seen = new Set<string>()
      let cursor: string | undefined
      do {
        const page = await listMembers(roomId, { cursor, limit: 100 })
        for (const item of page.items) all.set(item.user.userId, item)
        cursor = page.nextCursor ?? undefined
        if (cursor && seen.has(cursor)) throw new Error('重复的成员游标')
        if (cursor) seen.add(cursor)
      } while (cursor)
      members.value = [...all.values()]
    } catch (failure) {
      membersError.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
    } finally {
      membersLoading.value = false
      if (pending) { pending = false; void loadMembers() }
    }
  }

  const visibleCount = ref(PAGE_SIZE)
  const visibleMembers = computed(() => members.value.slice(0, visibleCount.value))
  function loadMoreMembers() { visibleCount.value += PAGE_SIZE }

  /** 移出学生：状态与事件由服务端提交，这里只做当前列表的本地更新。 */
  async function kick(userId: string, reason: string): Promise<boolean> {
    const text = reason.trim()
    if (!text) {
      membersError.value = '请填写移出原因'
      return false
    }
    if (kickingUserId.value) return false
    kickingUserId.value = userId
    membersError.value = ''
    const operation = beginOperation(`kick:${roomId}:${userId}`, { reason: text })
    try {
      await kickMember(roomId, userId, text, operation.key)
      completeOperation(operation)
      members.value = members.value.map(item =>
        item.user.userId === userId ? { ...item, membershipState: 'KICKED', online: false } : item,
      )
      return true
    } catch (failure) {
      membersError.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
      return false
    } finally {
      kickingUserId.value = ''
    }
  }

  function clearStale(): void {
    stale.value = null
  }

  return {
    room,
    snapshot,
    members,
    throughSeq,
    joinedCount,
    onlineCount,
    hasMoreMembers,
    loading,
    membersLoading,
    busy,
    kickingUserId,
    error,
    membersError,
    sessionExpired,
    stale,
    canRename,
    canStart,
    canEnd,
    load,
    installSnapshot,
    visibleMembers,
    loadMembers,
    loadMoreMembers,
    start,
    end,
    rename,
    kick,
    clearStale,
  }
}

export type RoomConsoleStore = ReturnType<typeof createRoomConsoleStore>
