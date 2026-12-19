<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiFailure, request } from '../../shared/api/client'
import type { components } from '../../shared/api/generated'
import { connectRoom, type ConnectionState, type IncomingSignal } from '../../shared/realtime/room-connection'
import type { RoomSession } from '../../shared/realtime/room-session'
import { parseSeq, type RoomEvent } from '../../shared/realtime/protocol'
import { teacherFailureText } from '../teacher/api/errors'
import { beginOperation, completeOperation } from '../teacher/api/idempotency'
import { createCall, readCurrentCall, readRtcConfig, sendCallMessage, updateCall } from '../teacher/api/requests'
import { RoomAudio, type RtcPath } from './room-audio'

type Schemas = components['schemas']
type Student = Schemas['Member']['user']
type Call = Schemas['Call']
type CallAction = Schemas['CallAction']['action']
type Hand = Schemas['Hand']
type Text = Schemas['TextMessage']
type Room = Schemas['Room']

const props = defineProps<{
  roomId: string
  userId: string
  role: 'TEACHER' | 'STUDENT'
  students?: Student[]
  relayOnly?: boolean
  /** 页面已建立的共享实时会话；提供后本面板不再自建连接。 */
  session?: RoomSession
}>()
const emit = defineEmits<{
  room: [room: Room]
  membersChanged: []
  closed: [code: number]
}>()

const room = ref<Room | null>(null)
const hands = ref<Hand[]>([])
const call = ref<Call | null>(null)
const messages = ref<Text[]>([])
const connectionState = ref<ConnectionState>('connecting')
const instanceId = ref('')
const error = ref('')
const actionHint = ref('')
const busy = ref(false)
const selectedStudent = ref('')
const draft = ref('')
const audioElement = ref<HTMLAudioElement | null>(null)
const playbackBlocked = ref(false)
const rtcPath = ref<RtcPath>('unknown')
const mediaStatus = ref('off')
let remoteStream: MediaStream | null = null
let connection: ReturnType<typeof connectRoom> | undefined
let detach: Array<() => void> = []
let pendingSignals: IncomingSignal[] = []
const pendingAutomatic = new Set<string>()

const isTeacher = computed(() => props.role === 'TEACHER')
const online = computed(() => connectionState.value === 'online')
const running = computed(() => room.value?.state === 'RUNNING')
const canAct = computed(() => online.value && running.value && !busy.value)
const sortedHands = computed(() => [...hands.value].sort((a, b) => {
  const left = parseSeq(a.queueSeq), right = parseSeq(b.queueSeq)
  return left < right ? -1 : left > right ? 1 : 0
}))
const currentMessages = computed(() => messages.value.filter(message => message.callId === call.value?.callId))
const otherParticipant = computed(() => {
  if (!call.value) return ''
  if (!isTeacher.value) return '老师'
  return props.students?.find(student => student.userId === call.value?.studentId)?.displayName ?? '受邀学生'
})

const media = new RoomAudio(props.userId, props.relayOnly ?? false, {
  config: callId => readRtcConfig(props.roomId, callId),
  send: signal => props.session?.send(signal) ?? connection?.send(signal) ?? false,
  remoteAudio: stream => {
    remoteStream = stream
    playbackBlocked.value = false
    void playRemoteAudio()
  },
  status: value => { mediaStatus.value = value },
  path: value => { rtcPath.value = value },
  connected: callId => { void automaticChange(callId, 'CONNECTED') },
  microphoneUnavailable: callId => {
    actionHint.value = '麦克风无法使用，正在切换到文字。'
    void automaticChange(callId, 'SWITCH_TO_TEXT')
  },
})

watch(audioElement, () => { void playRemoteAudio() })

async function playRemoteAudio() {
  const element = audioElement.value
  const stream = remoteStream
  if (!element) return
  if (element.srcObject !== stream) element.srcObject = stream
  if (stream) {
    try {
      await element.play()
      playbackBlocked.value = false
    } catch {
      if (remoteStream === stream) playbackBlocked.value = true
    }
  }
}

function updateRoom(value: Room) {
  room.value = value
  emit('room', value)
}

function updateActiveCall(value: Call | null) {
  const previous = call.value
  if (value?.callId !== previous?.callId) {
    draft.value = ''
    actionHint.value = ''
    pendingSignals = []
  }
  call.value = value
  media.setCall(value)
  if (value?.state === 'CONNECTING' || value?.state === 'ACTIVE') {
    const waiting = pendingSignals
    pendingSignals = []
    for (const frame of waiting) media.receive(frame)
  }
}

function applyEvents(events: RoomEvent[]) {
  for (const event of events) {
    switch (event.type) {
      case 'ROOM_UPDATED':
      case 'ROOM_STARTED':
      case 'ROOM_ENDED':
        updateRoom(event.payload.room as Room)
        break
      case 'MEMBER_JOINED':
      case 'MEMBER_KICKED':
      case 'MEMBER_LEFT':
        if (isTeacher.value) emit('membersChanged')
        break
      case 'HAND_RAISED': {
        const hand = event.payload.hand as Hand
        hands.value = [...hands.value.filter(item => item.handId !== hand.handId), hand]
        break
      }
      case 'HAND_CANCELLED':
        hands.value = hands.value.filter(hand => hand.handId !== event.payload.handId)
        break
      case 'CALL_CHANGED': {
        const value = event.payload.call as Call
        if (value.handId) hands.value = hands.value.filter(hand => hand.handId !== value.handId)
        if (['INVITED', 'CONNECTING', 'ACTIVE'].includes(value.state)) {
          updateActiveCall(value)
        } else if (call.value?.callId === value.callId) {
          updateActiveCall(null)
          actionHint.value = value.state === 'EXPIRED' ? '邀请已超时。' : value.state === 'DECLINED' ? '邀请已被拒绝。' : '互动已结束。'
        }
        break
      }
      case 'CALL_TEXT': {
        const message = event.payload.message as Text
        if (!messages.value.some(item => item.messageId === message.messageId)) {
          messages.value = [...messages.value.slice(-49), message]
        }
      }
    }
  }
}

function handleSignal(frame: IncomingSignal) {
  if (call.value?.state === 'INVITED' && call.value.callId === frame.payload.callId) {
    if (pendingSignals.length < 128) pendingSignals.push(frame)
  } else {
    media.receive(frame)
  }
}

function applySnapshot(value: Schemas['Snapshot']) {
  updateRoom(value.room)
  hands.value = value.hands
  messages.value = value.recentMessages
  updateActiveCall(value.activeCall)
}

function closeMedia(code: number) {
  media.close()
  emit('closed', code)
}

onMounted(() => {
  if (props.session) {
    const session = props.session
    detach.push(session.onSnapshot(applySnapshot))
    detach.push(session.onEvents(applyEvents))
    detach.push(session.onSignal(handleSignal))
    detach.push(session.onClosed(closeMedia))
    detach.push(watch(session.state, value => {
      connectionState.value = value
      media.setOnline(value === 'online')
    }, { immediate: true }))
    detach.push(watch(session.instanceId, value => {
      if (value) instanceId.value = value
    }, { immediate: true }))
    return
  }
  connection = connectRoom(props.roomId, {
    loadSnapshot: signal => request<Schemas['Snapshot']>(`/rooms/${props.roomId}/snapshot`, { signal }),
    snapshot: applySnapshot,
    events: applyEvents,
    signal: handleSignal,
    state: (state, instance) => {
      connectionState.value = state
      if (instance) instanceId.value = instance
      media.setOnline(state === 'online')
    },
    closed: closeMedia,
  })
})

onBeforeUnmount(() => {
  for (const off of detach) off()
  detach = []
  connection?.disconnect()
  media.close()
})

function operate<T>(name: string, body: unknown, run: (key: string) => Promise<T>): Promise<T> {
  const operation = beginOperation(`${props.userId}:${props.roomId}:${name}`, body)
  return run(operation.key).then(value => {
    completeOperation(operation)
    return value
  })
}

async function execute(operation: () => Promise<unknown>) {
  if (!canAct.value) return
  busy.value = true
  error.value = ''
  actionHint.value = ''
  try {
    await operation()
  } catch (failure) {
    error.value = teacherFailureText(failure)
    if (failure instanceof ApiFailure && failure.status === 401) emit('closed', 4401)
  } finally {
    busy.value = false
  }
}

function hand(action: 'raise' | 'cancel') {
  const path = `/rooms/${props.roomId}/hands`
  return execute(() => operate(action, null, key => request(
    action === 'raise' ? path : `${path}/me`,
    { method: action === 'raise' ? 'POST' : 'DELETE', idempotencyKey: key },
  )))
}

function invite(studentId: string, handId: string | null) {
  if (!studentId || call.value) return
  const body = { studentId, handId }
  return execute(() => operate('invite', body, key => createCall(props.roomId, body, key)))
}

function sendAction(value: Call, action: CallAction) {
  const body = { action, expectedVersion: value.version }
  return operate(`${value.callId}:${action}`, body, key => updateCall(props.roomId, value.callId, body, key))
}

function change(action: CallAction) {
  const value = call.value
  if (value) return execute(() => sendAction(value, action))
}

async function automaticChange(callId: string, action: 'CONNECTED' | 'SWITCH_TO_TEXT') {
  function isCurrent(value: Call | null): value is Call {
    if (!value || value.callId !== callId || value.mediaMode !== 'AUDIO') return false
    return action !== 'CONNECTED' || !(isTeacher.value ? value.teacherConnected : value.studentConnected)
  }
  let value = call.value
  const name = `${callId}:${action}`
  if (pendingAutomatic.has(name) || !isCurrent(value)) return
  pendingAutomatic.add(name)
  try {
    for (let attempt = 0; attempt < 4 && isCurrent(value) && isCurrent(call.value); attempt++) {
      try {
        await sendAction(value, action)
        return
      } catch (failure) {
        if (failure instanceof ApiFailure && failure.code === 'VERSION_CONFLICT') {
          value = await readCurrentCall(props.roomId)
        } else if (failure instanceof TypeError || failure instanceof ApiFailure && [502, 503, 504].includes(failure.status)) {
          if (attempt === 3) throw failure
          await new Promise(resolve => window.setTimeout(resolve, 600))
        } else {
          throw failure
        }
      }
    }
  } catch (failure) {
    if (isCurrent(call.value)) error.value = teacherFailureText(failure)
  } finally {
    pendingAutomatic.delete(name)
  }
}

function sendMessage() {
  const value = call.value
  const text = draft.value.trim()
  if (!value || !text) return
  const callId = value.callId
  return execute(async () => {
    await operate(`${callId}:text`, text, key => sendCallMessage(props.roomId, callId, text, key))
    if (call.value?.callId === callId) draft.value = ''
  })
}

const mediaLabels: Record<string, string> = {
  waiting: '等待连接', connecting: '正在连接语音', connected: '语音已连接',
  reconnecting: '正在恢复语音', unavailable: '麦克风不可用',
}
</script>

<template>
  <section
    class="interaction-panel"
    aria-labelledby="interaction-heading"
    :data-instance="instanceId"
    :data-connection="connectionState"
    :data-rtc-path="rtcPath"
  >
    <header>
      <h2 id="interaction-heading">课堂互动</h2>
      <span role="status">{{ online ? '已连接' : '正在连接课堂…' }}</span>
    </header>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="actionHint" role="status">{{ actionHint }}</p>

    <template v-if="running">
      <div v-if="isTeacher">
        <h3>举手队列</h3>
        <ol v-if="sortedHands.length" class="queue">
          <li v-for="entry in sortedHands" :key="entry.handId" :data-hand-id="entry.handId" :data-queue-seq="entry.queueSeq" :data-raised-at="entry.raisedAt">
            <span>{{ entry.displayName }}</span>
            <button type="button" class="secondary" :disabled="!canAct || !!call" @click="invite(entry.userId, entry.handId)">
              邀请连麦
            </button>
          </li>
        </ol>
        <p v-else class="muted">暂时没有人举手。</p>

        <div v-if="students?.length && !call" class="direct-invite">
          <div>
            <label for="direct-student">直接点名</label>
            <select id="direct-student" v-model="selectedStudent">
              <option value="">选择学生</option>
              <option v-for="student in students" :key="student.userId" :value="student.userId">{{ student.displayName }}</option>
            </select>
          </div>
          <button type="button" class="secondary" :disabled="!canAct || !selectedStudent" @click="invite(selectedStudent, null)">
            发送邀请
          </button>
        </div>
      </div>
      <div v-else>
        <button v-if="hands.length" type="button" class="secondary" :disabled="!canAct" @click="hand('cancel')">撤回举手</button>
        <button v-else type="button" :disabled="!canAct || !!call" @click="hand('raise')">举手</button>
      </div>

      <div v-if="call" class="call" data-testid="active-call" :data-call-id="call.callId" :data-call-state="call.state" :data-media-mode="call.mediaMode">
        <h3>{{ isTeacher ? '与' + otherParticipant + '互动' : '与老师互动' }}</h3>
        <p v-if="call.state === 'INVITED'" role="status">{{ isTeacher ? '等待学生回应。' : '老师邀请你连麦。' }}</p>
        <p v-else role="status">{{ call.mediaMode === 'TEXT' ? '文字交流' : mediaLabels[mediaStatus] ?? '等待语音连接' }}</p>

        <div class="actions">
          <template v-if="!isTeacher && call.state === 'INVITED'">
            <button type="button" :disabled="!canAct" @click="change('ACCEPT')">接受连麦</button>
            <button type="button" class="secondary" :disabled="!canAct" @click="change('DECLINE')">拒绝</button>
          </template>
          <template v-else>
            <button v-if="call.state !== 'INVITED' && call.mediaMode === 'AUDIO'" type="button" class="secondary" :disabled="!canAct" @click="change('SWITCH_TO_TEXT')">切换到文字</button>
            <button type="button" class="secondary" :disabled="!canAct" @click="change('END')">{{ call.state === 'INVITED' ? '撤回邀请' : '结束互动' }}</button>
          </template>
        </div>

        <audio v-if="call.mediaMode === 'AUDIO' && call.state !== 'INVITED'" ref="audioElement" autoplay controls aria-label="对方的语音" />
        <button v-if="playbackBlocked" type="button" class="secondary" @click="playRemoteAudio()">播放对方语音</button>

        <ul class="messages" aria-label="互动消息" aria-live="polite">
          <li v-for="message in currentMessages" :key="message.messageId">
            <strong>{{ message.senderId === userId ? '我' : otherParticipant }}</strong>
            <span>{{ message.text }}</span>
          </li>
        </ul>
        <form class="message-form" @submit.prevent="sendMessage">
          <label for="interaction-message">文字消息</label>
          <div>
            <input id="interaction-message" v-model="draft" maxlength="1000" autocomplete="off" />
            <button :disabled="!canAct || !draft.trim()">发送</button>
          </div>
        </form>
      </div>
    </template>
    <p v-else-if="room" class="muted">{{ room.state === 'ENDED' ? '课堂已结束。' : '开课后可以举手和连麦。' }}</p>
  </section>
</template>

<style scoped>
.interaction-panel { margin-top: 24px; padding: 24px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
header { justify-content: space-between; flex-wrap: wrap; gap: 8px; margin-bottom: 16px; padding-bottom: 8px; }
header h2 { margin: 0; }
header span { color: #53676d; font-size: .9rem; }
h3 { margin: 12px 0 6px; }
p { margin-bottom: 12px; }
.queue { padding-left: 28px; }
.queue li { margin: 6px 0; }
.queue button { margin-left: 12px; }
.direct-invite, .actions, .message-form > div { display: flex; align-items: flex-end; flex-wrap: wrap; gap: 8px; }
.direct-invite label { margin: 0 0 4px; }
.direct-invite select { min-height: 38px; max-width: 100%; padding: 4px 8px; font: inherit; }
.secondary { margin-left: 0; }
.call { margin-top: 16px; padding-top: 12px; border-top: 1px solid #d8e0dc; }
audio { display: block; max-width: 100%; margin-top: 12px; }
.messages { max-height: 14rem; overflow: auto; margin: 12px 0 0; padding: 0; list-style: none; }
.messages li { display: flex; align-items: baseline; gap: 8px; padding: 4px 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.messages strong { color: #246454; flex-shrink: 0; }
.message-form input { flex: 1 1 180px; }
.message-form button { width: auto; margin: 0; }
</style>
