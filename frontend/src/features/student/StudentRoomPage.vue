<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiFailure, request } from '../../shared/api/client'
import type { components } from '../../shared/api/generated'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import InteractionPanel from '../interaction/InteractionPanel.vue'
import { teacherFailureText } from '../teacher/api/errors'
import { beginOperation, completeOperation } from '../teacher/api/idempotency'

const route = useRoute()
const router = useRouter()
const roomId = computed(() => String(route.params.roomId))
const room = ref<components['schemas']['Room'] | null>(null)
const busy = ref(false)
const error = ref('')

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
    <button type="button" class="secondary leave-room" :disabled="busy" @click="leave">
      {{ busy ? '正在离开…' : '离开课堂' }}
    </button>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <InteractionPanel
      v-if="currentUser"
      :key="roomId"
      :room-id="roomId"
      :user-id="currentUser.userId"
      :relay-only="route.query.rtcRelayOnly === '1'"
      role="STUDENT"
      @room="room = $event"
      @closed="closed"
    />
  </WorkspaceShell>
</template>

<style scoped>
.leave-room { margin-left: 0; }
</style>
