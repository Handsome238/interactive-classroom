<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import TeacherReplayRound from '../teacher/components/TeacherReplayRound.vue'
import RoundCard from '../student/components/RoundCard.vue'
import ReplayControls from './ReplayControls.vue'
import { waitingQueue } from './replay-state'
import { useReplayPlayer } from './use-replay-player'

const route = useRoute()
const roomId = String(route.params.roomId)
const viewerId = currentUser.value?.userId ?? ''
const { view, player } = useReplayPlayer({ roomId, viewerId })

const manifest = computed(() => view.value.manifest)
const state = computed(() => view.value.state)
const empty = computed(() => manifest.value !== null && manifest.value.headSeq === '0')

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

onMounted(() => {
  void player.open()
})
</script>

<template>
  <WorkspaceShell :title="state.room?.title ? `${state.room.title} · 回放` : '课堂回放'">
    <RouterLink v-if="currentUser?.role === 'TEACHER'" :to="'/teacher/rooms/' + roomId">返回课堂控制台</RouterLink>
    <p v-if="view.error" class="error" role="alert">{{ view.error }}</p>

    <section v-if="empty" class="empty">
      <p>这个课堂还没有可回放的事件。</p>
    </section>

    <template v-else-if="manifest">
      <ReplayControls :view="view" :player="player" />

      <TeacherReplayRound
        v-if="currentUser?.role === 'TEACHER' && state.activeRound"
        :round="state.activeRound"
        :stats="state.teacherStats"
      />
      <RoundCard
        v-else-if="state.activeRound"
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
.empty { padding: 24px; border: 1px dashed #d8e0dc; border-radius: 12px; color: #6b7a74; }
.block { margin-top: 20px; }
.block h3 { margin: 0 0 8px; font-size: 15px; }
.block ol { list-style: none; padding: 0; display: grid; gap: 6px; }
.block li { display: flex; gap: 10px; padding: 8px 12px; border: 1px solid #d8e0dc; border-radius: 8px; background: #fff; }
.block p { margin: 0; padding: 8px 12px; border: 1px solid #d8e0dc; border-radius: 8px; background: #fff; }
.seq { color: #9aa8a2; font-variant-numeric: tabular-nums; }
.who { color: #1b6b4a; }
.text { flex: 1; }
</style>
