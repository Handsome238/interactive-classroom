<script setup lang="ts">
import { ref } from 'vue'

defineProps<{ busy: boolean; error: string }>()
const emit = defineEmits<{ submit: [input: { title: string; capacity: number }]; cancel: [] }>()

const title = ref('')
const capacity = ref<number | string>(60)
const localError = ref('')

function submit() {
  const trimmed = title.value.trim()
  if (trimmed.length === 0) {
    localError.value = '请填写课堂名称'
    return
  }
  if (trimmed.length > 100) {
    localError.value = '课堂名称不能超过 100 个字符'
    return
  }
  const value = Number(capacity.value)
  if (!Number.isInteger(value) || value < 1 || value > 200) {
    localError.value = '学生容量需为 1 到 200 之间的整数'
    return
  }
  localError.value = ''
  emit('submit', { title: trimmed, capacity: value })
}
</script>

<template>
  <form class="create-room" @submit.prevent="submit">
    <h2>新建课堂</h2>
    <p class="muted">创建后可进入课堂控制台开课，并向学生展示 6 位加入码。</p>
    <label for="room-title">课堂名称</label>
    <input id="room-title" v-model="title" maxlength="100" required />
    <label for="room-capacity">学生容量</label>
    <input id="room-capacity" v-model.number="capacity" type="number" min="1" max="200" step="1" required />
    <p class="muted">范围 1–200，不含教师本人。</p>
    <p v-if="localError" class="error" role="alert">{{ localError }}</p>
    <p v-else-if="error" class="error" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="submit" :disabled="busy">{{ busy ? '正在创建…' : '创建课堂' }}</button>
      <button type="button" class="secondary" :disabled="busy" @click="emit('cancel')">取消</button>
    </div>
  </form>
</template>

<style scoped>
.create-room { margin: 24px 0 32px; padding: 28px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; max-width: 560px; }
.actions { display: flex; align-items: center; gap: 8px; margin-top: 24px; }
</style>
