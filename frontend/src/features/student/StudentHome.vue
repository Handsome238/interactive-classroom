<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request } from '../../shared/api/client'
import type { components } from '../../shared/api/generated'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import { listMyRooms } from '../teacher/api/requests'
import { teacherFailureText } from '../teacher/api/errors'
import { beginOperation, completeOperation } from '../teacher/api/idempotency'

const route = useRoute()
const router = useRouter()
const joinCode = ref('')
const busy = ref(false)
const error = ref('')
const alertElement = ref<HTMLElement | null>(null)

const rooms = ref<components['schemas']['Room'][]>([])
const loading = ref(false)
const historyError = ref('')
const cursor = ref<string | null>(null)
let requestId = 0

async function loadHistory() {
  const id = ++requestId
  loading.value = true
  historyError.value = ''
  try {
    const page = await listMyRooms({ cursor: cursor.value ?? undefined })
    if (id !== requestId) return
    rooms.value.push(...page.items)
    cursor.value = page.nextCursor
  } catch (failure) {
    if (id === requestId) historyError.value = teacherFailureText(failure)
  } finally {
    if (id === requestId) loading.value = false
  }
}

watch(() => currentUser.value?.userId, userId => {
  requestId++
  rooms.value = []
  cursor.value = null
  if (userId) void loadHistory()
}, { immediate: true })

/** 加入失败时把焦点移到错误提示，键盘用户不必自己寻找错误位置。 */
watch(error, value => {
  if (!value) return
  void nextTick(() => alertElement.value?.focus())
})

async function join() {
  if (busy.value) return
  const body = { joinCode: joinCode.value.trim() }
  const operation = beginOperation(`${currentUser.value?.userId}:student:join`, body)
  busy.value = true
  error.value = ''
  try {
    const membership = await request<components['schemas']['Membership']>('/memberships', {
      method: 'POST', body, idempotencyKey: operation.key,
    })
    completeOperation(operation)
    await router.push({
      name: 'student-room',
      params: { roomId: membership.room.roomId },
      query: route.query.rtcRelayOnly === '1' ? { rtcRelayOnly: '1' } : {},
    })
  } catch (failure) {
    error.value = teacherFailureText(failure)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <WorkspaceShell title="学生工作区">
    <form class="join" @submit.prevent="join">
      <h2>加入课堂</h2>
      <label for="join-code">6 位加入码</label>
      <input
        id="join-code"
        v-model="joinCode"
        inputmode="numeric"
        pattern="[0-9]{6}"
        minlength="6"
        maxlength="6"
        autocomplete="off"
        :aria-invalid="error ? 'true' : undefined"
        :aria-describedby="error ? 'join-error' : undefined"
        required
      />
      <p v-if="error" id="join-error" ref="alertElement" class="error" role="alert" tabindex="-1">
        {{ error }}
      </p>
      <button :disabled="busy">{{ busy ? '正在加入…' : '加入课堂' }}</button>
    </form>
    <p v-if="route.query.removed === '1'" role="status">你已离开这个课堂，或课堂访问已被撤销。</p>
    <section class="history" aria-labelledby="history-title">
      <h2 id="history-title">我的课堂回放</h2>
      <ul>
        <li v-for="room in rooms" :key="room.roomId">
          <RouterLink :to="{ name: 'student-replay', params: { roomId: room.roomId } }">
            {{ room.title }}
          </RouterLink>
          <span>{{ room.state === 'ENDED' ? '已结束' : room.state === 'RUNNING' ? '进行中' : '未开始' }}</span>
        </li>
      </ul>
      <p v-if="historyError" role="alert" class="error">{{ historyError }}</p>
      <p v-else-if="loading" role="status">正在加载课堂…</p>
      <p v-else-if="!rooms.length">还没有可回放的课堂。</p>
      <button v-if="!loading && (cursor || historyError)" type="button" class="secondary" @click="loadHistory">
        {{ historyError ? '重新加载' : '加载更多' }}
      </button>
    </section>
  </WorkspaceShell>
</template>

<style scoped>
.join { max-width: 420px; margin: 0 0 24px; padding: 24px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
.history ul { list-style: none; padding: 0; }
.history li { display: flex; gap: 16px; justify-content: space-between; padding: 12px 0; border-bottom: 1px solid #d8e0dc; }
.history a { color: #176747; overflow-wrap: anywhere; }
.history span { flex: none; color: #50645b; }
</style>
