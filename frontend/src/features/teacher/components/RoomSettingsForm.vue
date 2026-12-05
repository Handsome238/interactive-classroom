<script setup lang="ts">
import { ref } from 'vue'

const props = defineProps<{ title: string; capacity: number; minCapacity: number; busy: boolean; error: string }>()
const emit = defineEmits<{ save: [input: { title: string; capacity: number }]; cancel: [] }>()

const title = ref(props.title)
const capacity = ref<number | string>(props.capacity)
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
  if (value < props.minCapacity) {
    localError.value = `容量不能小于已加入的 ${props.minCapacity} 名学生`
    return
  }
  localError.value = ''
  emit('save', { title: trimmed, capacity: value })
}
</script>

<template>
  <form class="settings" @submit.prevent="submit">
    <label for="edit-title">课堂名称</label>
    <input id="edit-title" v-model="title" maxlength="100" required />
    <label for="edit-capacity">学生容量</label>
    <input id="edit-capacity" v-model.number="capacity" type="number" min="1" max="200" step="1" required />
    <p class="muted">只能在课堂开始前修改；容量不能小于已加入学生数。</p>
    <p v-if="localError" class="error" role="alert">{{ localError }}</p>
    <p v-else-if="error" class="error" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="submit" :disabled="busy">{{ busy ? '正在保存…' : '保存修改' }}</button>
      <button type="button" class="secondary" :disabled="busy" @click="emit('cancel')">取消</button>
    </div>
  </form>
</template>

<style scoped>
.settings { margin-top: 20px; padding: 20px; border: 1px dashed #c9d6d0; border-radius: 10px; max-width: 480px; }
.actions { display: flex; gap: 8px; margin-top: 20px; }
</style>
