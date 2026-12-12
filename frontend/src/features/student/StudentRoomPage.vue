<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiFailure, request } from '../../shared/api/client'
import { remainingMs } from '../../shared/api/server-clock'
import type { components } from '../../shared/api/generated'
import { createRoomSession, type RoomSession } from '../../shared/realtime/room-session'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import InteractionPanel from '../interaction/InteractionPanel.vue'
import { teacherFailureText } from '../teacher/api/errors'
import { beginOperation, completeOperation } from '../teacher/api/idempotency'
import RoundCard from './components/RoundCard.vue'
import { canAnswer, emptyRoundState, reduceRound, snapshotToRoundState, type RoundState } from './state/round-state'

type Room = components['schemas']['Room']
type Snapshot = components['schemas']['Snapshot']

const route = useRoute()
const router = useRouter()
const roomId = computed(() => String(route.params.roomId))
const room = ref<Room | null>(null)
const session = shallowRef<RoomSession | null>(null)
const roundState = shallowRef<RoundState>(emptyRoundState)
const selected = ref<string[]>([])
const tick = ref(0)
const busy = ref(false)
const error = ref('')
let detachSnapshot: (() => void) | undefined
let detachEvents: (() => void) | undefined
let ticker: number | undefined

const connection = computed(() => session.value?.state.value ?? 'connecting')
const instanceId = computed(() => session.value?.instanceId.value ?? '')
const round = computed(() => roundState.value.round)
const remaining = computed(() => {
  void tick.value
  const deadlineAt = round.value?.deadlineAt
  return deadlineAt ? remainingMs(deadlineAt) : null
})
const answerable = computed(() => canAnswer(round.value, remaining.value))

/** 页面层持有唯一连接；答题区与互动面板共用同一份快照和游标。 */
function open(id: string) {
  detachSnapshot?.()
  detachEvents?.()
  session.value?.disconnect()
  const created = createRoomSession(id, signal => request<Snapshot>(`/rooms/${id}/snapshot`, { signal }))
  session.value = created
  detachSnapshot = created.onSnapshot(value => {
    room.value = value.room
    roundState.value = snapshotToRoundState(value)
  })
  detachEvents = created.onEvents(events => {
    roundState.value = reduceRound(roundState.value, events, currentUser.value?.userId ?? '')
  })
}

open(roomId.value)
watch(roomId, id => {
  room.value = null
  roundState.value = emptyRoundState
  selected.value = []
  open(id)
})
// 换到新轮次时清空上一轮的选择；同一轮次重连后保留。
watch(() => round.value?.roundId, () => { selected.value = [] })

// 用递增计数触发重算，不依赖本地系统时间；真正的时间来自 server-clock 的单调时钟。
ticker = window.setInterval(() => { tick.value += 1 }, 500)

onBeforeUnmount(() => {
  window.clearInterval(ticker)
  detachSnapshot?.()
  detachEvents?.()
  session.value?.disconnect()
  session.value = null
})

function closed(code: number) {
  if (code === 4401) {
    currentUser.value = null
    void router.replace('/login')
  } else {
    void router.replace({ path: '/student', query: busy.value ? {} : { removed: '1' } })
  }
}

async function leave() {
  if (busy.value) return
  const operation = beginOperation(`${currentUser.value?.userId}:${roomId.value}:leave`, null)
  busy.value = true
  error.value = ''
  try {
    await request(`/rooms/${roomId.value}/leave`, { method: 'POST', idempotencyKey: operation.key })
    completeOperation(operation)
    await router.replace('/student')
  } catch (failure) {
    if (failure instanceof ApiFailure && failure.status === 401) closed(4401)
    else error.value = teacherFailureText(failure)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <WorkspaceShell :title="room?.title ?? '学生课堂'">
    <div class="toolbar">
      <span class="link" :data-connection="connection" role="status">
        {{ connection === 'online' ? '已连接' : connection === 'connecting' ? '正在连接…' : '连接已断开，正在重连…' }}
        <template v-if="instanceId">（{{ instanceId }}）</template>
      </span>
      <button type="button" class="secondary" @click="router.push({ name: 'student-replay', params: { roomId } })">
        课堂回放
      </button>
      <button type="button" class="secondary" :disabled="busy" @click="leave">
        {{ busy ? '正在离开…' : '离开课堂' }}
      </button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <RoundCard
      v-if="round"
      :round="round"
      :selected="selected"
      :remaining="remaining"
      :submitted="roundState.myAnswer"
      :disabled="!answerable"
      @select="selected = $event"
    />
    <p v-else class="waiting">等待老师发布题目…</p>

    <InteractionPanel
      v-if="currentUser && session"
      :key="roomId"
      :room-id="roomId"
      :user-id="currentUser.userId"
      :relay-only="route.query.rtcRelayOnly === '1'"
      :session="session"
      role="STUDENT"
      @room="room = $event"
      @closed="closed"
    />
  </WorkspaceShell>
</template>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 12px; margin-bottom: 16px; }
.link { font-size: 13px; color: #1b6b4a; }
.link[data-connection='offline'] { color: #b3402f; }
.link[data-connection='connecting'] { color: #7a5b1b; }
.waiting { padding: 32px; border: 1px dashed #d8e0dc; border-radius: 12px; color: #6b7a74; }
</style>
