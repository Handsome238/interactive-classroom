<script setup lang="ts">
import { computed, onMounted, ref, shallowRef } from 'vue'
import { useRoute } from 'vue-router'
import { ApiFailure, request } from '../../shared/api/client'
import type { components } from '../../shared/api/generated'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import RoundCard from '../student/components/RoundCard.vue'
import { emptyReplayState, applyReplayEvents, replayFromSnapshot, waitingQueue, type ReplayState } from './replay-state'

type Manifest = components['schemas']['ReplayManifest']
type ReplaySnapshot = components['schemas']['ReplaySnapshot']
type EventPage = components['schemas']['EventPage']

const route = useRoute()
const roomId = computed(() => String(route.params.roomId))
const manifest = shallowRef<Manifest | null>(null)
const state = shallowRef<ReplayState>(emptyReplayState())
const position = ref(1000)
const applied = ref('0')
const loading = ref(false)
const error = ref('')
const viewerId = computed(() => currentUser.value?.userId ?? '')

const empty = computed(() => manifest.value !== null && manifest.value.headSeq === '0')
const duration = computed(() => {
  const ms = manifest.value?.durationMs ?? 0
  const total = Math.round(ms / 1000)
  return `${Math.floor(total / 60)} 分 ${total % 60} 秒`
})

const selected = computed(() => {
  const answer = state.value.myAnswer
  const round = state.value.activeRound
  if (!answer || !round || answer.roundId !== round.roundId) return []
  return answer.selectedOptionIds
})

const queue = computed(() => waitingQueue(state.value))
const callLabel = computed(() => {
  const call = state.value.activeCall
  if (!call) return ''
  const stateText = call.state === 'ACTIVE' ? '已接通' : call.state === 'INVITED' ? '邀请中' : '连接中'
  return `${stateText} · ${call.mediaMode === 'AUDIO' ? '语音' : '文字'}`
})

/** 滑块用 0..1000 的刻度，映射到 firstSeq..headSeq，避免把大序号塞进 Number。 */
function targetSeq(): string {
  const value = manifest.value
  if (!value) return '0'
  const first = BigInt(value.firstSeq)
  const head = BigInt(value.headSeq)
  if (head <= first) return head.toString()
  return (first + ((head - first) * BigInt(Math.round(position.value))) / 1000n).toString()
}

async function seek() {
  const value = manifest.value
  if (!value || empty.value || loading.value) return
  const target = targetSeq()
  loading.value = true
  error.value = ''
  try {
    // 第 2 步：定位到不晚于目标序号的最近快照。返回的是快照本身，不是推进后的状态。
    const located = await request<ReplaySnapshot>(
      `/rooms/${roomId.value}/replay/snapshot?atSeq=${target}`,
    )
    let replay = replayFromSnapshot(located.snapshot)
    let cursor = located.snapshotSeq
    // 第 3 步：按页补齐到目标序号，用 scannedThroughSeq 推进游标。
    for (let page = 0; page < 200; page++) {
      if (BigInt(cursor) >= BigInt(target)) break
      const events = await request<EventPage>(
        `/rooms/${roomId.value}/events?afterSeq=${cursor}&untilSeq=${target}&limit=200`,
      )
      replay = applyReplayEvents(replay, events.events, viewerId.value)
      // 权限过滤后事件可能为空，但扫描上界必须前进；不前进说明已经到顶。
      if (BigInt(events.scannedThroughSeq) <= BigInt(cursor)) break
      cursor = events.scannedThroughSeq
    }
    state.value = replay
    applied.value = cursor
  } catch (failure) {
    if (failure instanceof ApiFailure) {
      if (failure.code === 'CURSOR_EXPIRED') error.value = '这部分历史已被清理，请重新打开回放。'
      else if (failure.code === 'CURSOR_AHEAD') error.value = '目标位置超出自习回放上界，请重新打开回放。'
      else if (failure.status === 403) error.value = '你没有这个课堂的回放权限。'
      else error.value = failure.message
    } else {
      error.value = '回放加载失败，请重试。'
    }
  } finally {
    loading.value = false
  }
}

async function open() {
  loading.value = true
  error.value = ''
  try {
    // 第 1 步：打开回放，固定本次会话的上界。
    manifest.value = await request<Manifest>(`/rooms/${roomId.value}/replay`)
    position.value = 1000
    await seek()
  } catch (failure) {
    error.value = failure instanceof ApiFailure ? failure.message : '无法打开回放。'
  } finally {
    loading.value = false
  }
}

onMounted(open)
</script>

<template>
  <WorkspaceShell :title="state.room?.title ? `${state.room.title} · 回放` : '课堂回放'">
    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <section v-if="empty" class="empty">
      <p>这个课堂还没有可回放的事件。</p>
    </section>

    <template v-else-if="manifest">
      <section class="controls">
        <label for="position">定位到事件 #{{ targetSeq() }}（已应用 {{ applied }}）</label>
        <input
          id="position"
          v-model.number="position"
          type="range"
          min="0"
          max="1000"
          step="1"
          :disabled="loading"
          @change="seek"
        />
        <div class="metrics">
          <span>可回放事件 {{ manifest.firstSeq }} – {{ manifest.headSeq }}</span>
          <span>时长 {{ duration }}</span>
          <span>上界固定于本次打开</span>
        </div>
      </section>

      <RoundCard
        v-if="state.activeRound"
        :round="state.activeRound"
        :selected="selected"
        :remaining="null"
        :submitted="state.myAnswer && state.myAnswer.roundId === state.activeRound.roundId ? state.myAnswer : null"
        :disabled="true"
        phase="idle"
        :can-submit="false"
        message=""
      />
      <p v-else class="empty">此刻课堂还没有开题。</p>

      <section v-if="queue.length" class="block">
        <h3>举手队列</h3>
        <ol>
          <li v-for="hand in queue" :key="hand.handId">
            <span class="seq">#{{ hand.queueSeq }}</span>
            <span class="who">{{ hand.displayName || hand.userId }}</span>
            <span class="text">{{ hand.state === 'WAITING' ? '等待中' : hand.state }}</span>
          </li>
        </ol>
      </section>

      <section v-if="state.activeCall" class="block">
        <h3>当前互动</h3>
        <p>{{ callLabel }}</p>
      </section>

      <section v-if="state.messages.length" class="block">
        <h3>课堂文字</h3>
        <ol>
          <li v-for="message in state.messages" :key="message.messageId">
            <span class="seq">#{{ message.roomSeq }}</span>
            <span class="who">{{ message.senderId === viewerId ? '我' : '对方' }}</span>
            <span class="text">{{ message.text }}</span>
          </li>
        </ol>
      </section>
    </template>
  </WorkspaceShell>
</template>

<style scoped>
.controls { display: grid; gap: 8px; margin-bottom: 20px; padding: 16px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
.controls label { font-size: 13px; color: #4a5a54; }
.controls input[type='range'] { width: 100%; }
.metrics { display: flex; gap: 16px; flex-wrap: wrap; font-size: 12px; color: #6b7a74; }
.empty { padding: 24px; border: 1px dashed #d8e0dc; border-radius: 12px; color: #6b7a74; }
.messages { margin-top: 20px; }
.block { margin-top: 20px; }
.block h3 { margin: 0 0 8px; font-size: 15px; }
.block ol { list-style: none; padding: 0; display: grid; gap: 6px; }
.block li { display: flex; gap: 10px; padding: 8px 12px; border: 1px solid #d8e0dc; border-radius: 8px; background: #fff; }
.block p { margin: 0; padding: 8px 12px; border: 1px solid #d8e0dc; border-radius: 8px; background: #fff; }
.seq { color: #9aa8a2; font-variant-numeric: tabular-nums; }
.who { color: #1b6b4a; }
.text { flex: 1; }
</style>
