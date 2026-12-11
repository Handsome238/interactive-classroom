<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import WorkspaceShell from '../../shared/components/WorkspaceShell.vue'
import { currentUser } from '../../shared/session'
import InteractionPanel from '../interaction/InteractionPanel.vue'
import MemberList from './components/MemberList.vue'
import RoomSettingsForm from './components/RoomSettingsForm.vue'
import { ROOM_STATE_LABEL, ROUND_STATE_LABEL, formatDateTime } from './state/labels'
import { createRoomConsoleStore } from './state/room-console'

const route = useRoute()
const router = useRouter()
const roomId = String(route.params.roomId ?? '')
const store = createRoomConsoleStore(roomId)
const {
  room,
  snapshot,
  members,
  throughSeq,
  joinedCount,
  onlineCount,
  hasMoreMembers,
  loading,
  membersLoading,
  busy,
  kickingUserId,
  error,
  membersError,
  sessionExpired,
  stale,
  canRename,
  canStart,
  canEnd,
} = store

const editing = ref(false)
const confirmingEnd = ref(false)
const copyState = ref<'idle' | 'copied' | 'failed'>('idle')
let copyTimer: number | undefined

const title = computed(() => room.value?.title ?? '课堂控制台')
const activeRound = computed(() => snapshot.value?.activeRound ?? null)
const presenceSampleAt = computed(() => members.value[0]?.presenceObservedAt ?? null)
const joinedStudents = computed(() => members.value.filter(member => member.membershipState === 'JOINED').map(member => member.user))

watch(sessionExpired, expired => {
  if (expired) interactionClosed(4401)
})

onBeforeUnmount(() => {
  if (copyTimer) window.clearTimeout(copyTimer)
})

onMounted(() => {
  void refresh()
})

async function refresh() {
  await store.load()
  if (room.value) await store.loadMembers()
}

function interactionClosed(code: number) {
  if (code === 4401) currentUser.value = null
  void router.replace(code === 4401 ? '/login' : '/teacher')
}

async function startClass() {
  await store.start()
}

async function endClass() {
  if ((await store.end()) === 'ok') confirmingEnd.value = false
}

async function saveSettings(input: { title: string; capacity: number }) {
  if ((await store.rename(input)) === 'ok') editing.value = false
}

async function kickMember(payload: { userId: string; reason: string }) {
  await store.kick(payload.userId, payload.reason)
}

async function copyJoinCode() {
  const code = room.value?.joinCode
  if (!code) return
  if (!navigator.clipboard) {
    copyState.value = 'failed'
    return
  }
  try {
    await navigator.clipboard.writeText(code)
    copyState.value = 'copied'
    copyTimer = window.setTimeout(() => (copyState.value = 'idle'), 2000)
  } catch {
    copyState.value = 'failed'
  }
}
</script>

<template>
  <WorkspaceShell :title="title">
    <div class="toolbar">
      <button class="secondary" @click="router.push('/teacher')">返回课堂列表</button>
      <div class="toolbar-right">
        <span v-if="room" class="badge" :data-state="room.state">{{ ROOM_STATE_LABEL[room.state] }}</span>
        <button class="secondary" :disabled="loading" @click="refresh()">{{ loading ? '正在刷新…' : '刷新' }}</button>
      </div>
    </div>

    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-if="stale" class="notice" role="status">
      <p>
        课堂已被其他操作更新为「{{ stale.state }}」版本 {{ stale.version }}，已重新读取最新状态。
        请核对后重新点击「{{ stale.label }}」。
      </p>
      <button class="secondary" @click="store.clearStale()">知道了</button>
    </div>

    <p v-if="loading && !room" class="muted">正在读取课堂…</p>

    <template v-if="room">
      <dl class="facts">
        <div class="fact-code">
          <dt>加入码</dt>
          <dd class="code">{{ room.joinCode ?? '—' }}</dd>
          <button class="secondary small" :disabled="!room.joinCode" @click="copyJoinCode">
            {{ copyState === 'copied' ? '已复制' : copyState === 'failed' ? '复制失败' : '复制' }}
          </button>
        </div>
        <div><dt>学生容量</dt><dd>{{ room.capacity }}</dd></div>
        <div><dt>已加入 / 在线</dt><dd>{{ joinedCount }} / {{ onlineCount }}</dd></div>
        <div><dt>课堂版本</dt><dd>{{ room.version }}</dd></div>
        <div><dt>快照序号</dt><dd class="code">{{ throughSeq }}</dd></div>
      </dl>

      <section class="panel">
        <div class="panel-head">
          <h2>课堂操作</h2>
          <span class="muted">状态变更携带版本校验，冲突时先刷新再确认</span>
        </div>

        <template v-if="canStart">
          <div class="actions">
            <button :disabled="busy !== ''" @click="startClass">{{ busy === 'start' ? '正在开始…' : '开始课堂' }}</button>
            <button v-if="canRename" class="secondary" :disabled="busy !== ''" @click="editing = !editing">
              {{ editing ? '收起修改' : '修改课堂信息' }}
            </button>
          </div>
          <RoomSettingsForm
            v-if="editing"
            :title="room.title"
            :capacity="room.capacity"
            :min-capacity="joinedCount"
            :busy="busy === 'rename'"
            :error="error"
            @save="saveSettings"
            @cancel="editing = false"
          />
          <p class="muted">开始后课堂进入 RUNNING；课堂信息只能在开始前修改。</p>
        </template>

        <template v-else-if="canEnd">
          <p v-if="!confirmingEnd" class="actions">
            <button :disabled="busy !== ''" @click="confirmingEnd = true">结束课堂</button>
          </p>
          <div v-else class="confirm-end">
            <p class="warn">结束课堂会关闭进行中的轮次并结束当前连麦，之后不能恢复。</p>
            <div class="actions">
              <button :disabled="busy !== ''" @click="endClass">{{ busy === 'end' ? '正在结束…' : '确认结束课堂' }}</button>
              <button class="secondary" :disabled="busy !== ''" @click="confirmingEnd = false">取消</button>
            </div>
          </div>
        </template>

        <p v-else class="muted">课堂已结束，保留查询、回放、诊断和对已截止题目的公布。</p>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h2>成员</h2>
          <span class="muted">
            在线状态为 15 秒心跳采样{{ presenceSampleAt ? `（采样于 ${formatDateTime(presenceSampleAt)}）` : '' }}，不作为作答资格依据
          </span>
        </div>
        <MemberList
          :members="members"
          :loading="membersLoading"
          :has-more="hasMoreMembers"
          :kicking-user-id="kickingUserId"
          :error="membersError"
          @load-more="store.loadMoreMembers()"
          @kick="kickMember"
        />
      </section>

      <InteractionPanel
        v-if="currentUser"
        :room-id="roomId"
        :user-id="currentUser.userId"
        :students="joinedStudents"
        :relay-only="route.query.rtcRelayOnly === '1'"
        role="TEACHER"
        @members-changed="store.loadMembers()"
        @closed="interactionClosed"
      />

      <section class="panel">
        <h2>当前轮次</h2>
        <template v-if="activeRound">
          <p class="round-head">
            <span class="badge" :data-state="activeRound.state">{{ ROUND_STATE_LABEL[activeRound.state] }}</span>
            <span>{{ activeRound.stem }}</span>
          </p>
          <dl class="facts">
            <div><dt>开题时间</dt><dd>{{ formatDateTime(activeRound.openedAt) }}</dd></div>
            <div><dt>截止时间</dt><dd>{{ formatDateTime(activeRound.deadlineAt) }}</dd></div>
            <div><dt>冻结人数</dt><dd>{{ activeRound.eligibleCount }}</dd></div>
          </dl>
        </template>
        <p v-else class="muted">还没有已发布的题目。</p>
      </section>

      <section class="panel">
        <h2>后续接入</h2>
        <ul class="todo">
          <li>发布、截止、公布与实时统计（B 的 API-23～32）</li>
          <li>知识点诊断与二次测验（G 的 API-44/45）</li>
          <li>演示看板（H 的 API-46）与课堂回放（G 的 API-42/43）</li>
        </ul>
      </section>
    </template>
  </WorkspaceShell>
</template>

<style scoped>
.toolbar { display: flex; justify-content: space-between; align-items: center; gap: 16px; margin-bottom: 24px; }
.toolbar .secondary { margin-left: 0; }
.toolbar-right { display: flex; align-items: center; gap: 12px; }
.badge { padding: 2px 10px; border-radius: 999px; background: #e8f0ec; color: #246454; font-weight: 600; }
.badge[data-state='RUNNING'] { background: #246454; color: #fff; }
.badge[data-state='ENDED'] { background: #eceae6; color: #6b6155; }
.notice { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 14px 18px; margin: 16px 0; border: 1px solid #e0d3a8; background: #fdf7e6; border-radius: 10px; }
.notice p { margin: 0; }
.facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); gap: 16px; margin: 24px 0; padding: 0; }
.facts div { padding: 16px; border: 1px solid #d8e0dc; border-radius: 10px; background: #fff; }
dt { color: #53676d; font-size: .85rem; }
dd { margin: 6px 0 0; font-size: 1.1rem; font-weight: 600; }
.code { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; letter-spacing: .08em; }
.fact-code { display: flex; flex-direction: column; align-items: flex-start; gap: 8px; }
.small { padding: 4px 12px; font-size: .85rem; }
.panel { margin-top: 24px; padding: 24px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
.panel-head { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 8px 24px; }
.panel-head h2 { margin-bottom: 0; }
.actions { display: flex; flex-wrap: wrap; gap: 8px; margin: 16px 0; }
.warn { color: #8a3b34; }
.confirm-end { margin-top: 8px; }
.round-head { display: flex; align-items: center; gap: 12px; font-size: 1.05rem; }
.todo { margin: 0; padding-left: 20px; color: #4a6269; }
</style>
