<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import CreateRoomForm from './components/CreateRoomForm.vue'
import type { RoomWrite } from './api/requests'
import { ROOM_STATE_LABEL, formatDateTime } from './state/labels'
import { createRoomsStore } from './state/rooms'

let disposed = false
onBeforeUnmount(() => { disposed = true })

const router = useRouter()
const { rooms, loading, loaded, error, hasMore, runningCount, load, loadMore, create } = createRoomsStore()

const creating = ref(false)
const createBusy = ref(false)
const createError = ref('')

onMounted(() => {
  if (!loaded.value) void load()
})

async function submit(input: RoomWrite) {
  createBusy.value = true
  createError.value = ''
  const room = await create(input)
  if (disposed) return
  createBusy.value = false
  if (!room) {
    createError.value = error.value
    return
  }
  creating.value = false
  await router.push(`/teacher/rooms/${room.roomId}`)
}

function openRoom(roomId: string) {
  void router.push(`/teacher/rooms/${roomId}`)
}
</script>

<template>
  <WorkspaceShell title="教师工作台">
    <div class="toolbar">
      <p class="muted summary">
        共 {{ rooms.length }} 个课堂<span v-if="runningCount > 0">，{{ runningCount }} 个进行中</span>。
      </p>
      <button v-if="!creating" @click="creating = true">新建课堂</button>
    </div>

    <CreateRoomForm v-if="creating" :busy="createBusy" :error="createError" @submit="submit" @cancel="creating = false" />

    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-else-if="loading && rooms.length === 0" class="muted">正在加载课堂…</p>
    <p v-else-if="loaded && rooms.length === 0" class="empty">还没有课堂。点击“新建课堂”准备第一节课。</p>

    <ul v-else class="room-list">
      <li v-for="room in rooms" :key="room.roomId" class="room-card">
        <div class="room-main">
          <h2>{{ room.title }}</h2>
          <p class="meta">
            <span class="badge" :data-state="room.state">{{ ROOM_STATE_LABEL[room.state] }}</span>
            <span>加入码 <strong>{{ room.joinCode ?? '—' }}</strong></span>
            <span>容量 {{ room.capacity }}</span>
            <span>创建于 {{ formatDateTime(room.createdAt) }}</span>
          </p>
        </div>
        <button class="secondary" @click="openRoom(room.roomId)">进入课堂</button>
      </li>
    </ul>

    <button v-if="hasMore" class="secondary load-more" :disabled="loading" @click="loadMore()">
      {{ loading ? '正在加载…' : '加载更多' }}
    </button>

    <p v-if="!creating && loaded" class="hint muted">
      课堂数据来自 <code>GET /rooms</code>；详情页安装 <code>GET /rooms/{roomId}/snapshot</code> 的 throughSeq 后继续订阅事件。
    </p>
  </WorkspaceShell>
</template>

<style scoped>
.toolbar { display: flex; justify-content: space-between; align-items: flex-end; gap: 24px; margin-bottom: 8px; }
.summary { margin-bottom: 0; }
.empty { padding: 48px 0; color: #53676d; }
.room-list { list-style: none; margin: 24px 0 0; padding: 0; display: grid; gap: 16px; }
.room-card { display: flex; justify-content: space-between; align-items: center; gap: 24px; padding: 24px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
.room-main { min-width: 0; }
.room-main h2 { font-size: 1.2rem; margin-bottom: 8px; }
.meta { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 20px; margin: 0; color: #4a6269; font-size: .9rem; }
.badge { padding: 2px 10px; border-radius: 999px; background: #e8f0ec; color: #246454; font-weight: 600; }
.badge[data-state='RUNNING'] { background: #246454; color: #fff; }
.badge[data-state='ENDED'] { background: #eceae6; color: #6b6155; }
.load-more { margin-top: 16px; }
.hint { margin-top: 40px; font-size: .85rem; }
</style>
