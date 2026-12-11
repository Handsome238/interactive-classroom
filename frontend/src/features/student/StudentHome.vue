<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { request } from '../../shared/api/client'
import type { components } from '../../shared/api/generated'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import { teacherFailureText } from '../teacher/api/errors'
import { beginOperation, completeOperation } from '../teacher/api/idempotency'

const route = useRoute()
const router = useRouter()
const joinCode = ref('')
const busy = ref(false)
const error = ref('')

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
        required
      />
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <button :disabled="busy">{{ busy ? '正在加入…' : '加入课堂' }}</button>
    </form>
    <p v-if="route.query.removed === '1'" role="status">你已离开这个课堂，或课堂访问已被撤销。</p>
  </WorkspaceShell>
</template>

<style scoped>
.join { max-width: 420px; margin: 0 0 24px; padding: 24px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
</style>
