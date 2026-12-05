import { computed, ref, shallowRef } from 'vue'
import { ApiFailure } from '../../../shared/api/client'
import { isSessionFailure, teacherFailureText } from '../api/errors'
import { beginOperation, completeOperation } from '../api/idempotency'
import { runVersionedWrite } from '../api/versioning'
import {
  endRoom,
  getRoom,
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
  const membersCursor = ref<string | null>(null)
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
  const hasMoreMembers = computed(() => membersCursor.value !== null)
  const canRename = computed(() => room.value?.state === 'CREATED')
  const canStart = computed(() => room.value?.state === 'CREATED')
  const canEnd = computed(() => room.value?.state === 'RUNNING')

  function install(next: Room): void {
    room.value = next
    if (snapshot.value) snapshot.value = { ...snapshot.value, room: next }
  }

  async function load(): Promise<void> {
    if (loading.value) return
    loading.value = true
    error.value = ''
    try {
      const [roomValue, snapshotValue] = await Promise.all([getRoom(roomId), readSnapshot(roomId)])
      room.value = roomValue
      snapshot.value = snapshotValue
    } catch (failure) {
      error.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
    } finally {
      loading.value = false
    }
  }

  /** 版本冲突后的重读入口；失败只记录提示，不覆盖页面已有数据。 */
  async function reloadRoom(): Promise<void> {
    try {
      install(await getRoom(roomId))
    } catch (failure) {
      error.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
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
      const outcome = await runVersionedWrite(() => request(current.version, operation.key), reloadRoom)
      if (outcome.status === 'ok') {
        completeOperation(operation)
        install(outcome.value)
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

  async function loadMembers(): Promise<void> {
    if (membersLoading.value) return
    membersLoading.value = true
    membersError.value = ''
    try {
      const page = await listMembers(roomId, { limit: PAGE_SIZE })
      members.value = page.items
      membersCursor.value = page.nextCursor
    } catch (failure) {
      membersError.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
    } finally {
      membersLoading.value = false
    }
  }

  async function loadMoreMembers(): Promise<void> {
    const cursor = membersCursor.value
    if (!cursor || membersLoading.value) return
    membersLoading.value = true
    membersError.value = ''
    try {
      const page = await listMembers(roomId, { cursor, limit: PAGE_SIZE })
      const known = new Set(members.value.map(item => item.user.userId))
      members.value = [...members.value, ...page.items.filter(item => !known.has(item.user.userId))]
      membersCursor.value = page.nextCursor
    } catch (failure) {
      membersError.value = teacherFailureText(failure)
      if (isSessionFailure(failure)) sessionExpired.value = true
    } finally {
      membersLoading.value = false
    }
  }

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
