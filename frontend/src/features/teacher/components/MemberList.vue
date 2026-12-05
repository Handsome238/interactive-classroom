<script setup lang="ts">
import { ref } from 'vue'
import type { Member } from '../api/requests'
import { MEMBERSHIP_LABEL, formatDateTime } from '../state/labels'

defineProps<{ members: Member[]; loading: boolean; hasMore: boolean; kickingUserId: string; error: string }>()
const emit = defineEmits<{ loadMore: []; kick: [payload: { userId: string; reason: string }] }>()

const confirming = ref('')
const reason = ref('')

function begin(member: Member) {
  confirming.value = member.user.userId
  reason.value = '违反课堂纪律'
}

function cancel() {
  confirming.value = ''
  reason.value = ''
}

function submit(member: Member) {
  const text = reason.value.trim()
  if (!text) return
  emit('kick', { userId: member.user.userId, reason: text })
  confirming.value = ''
  reason.value = ''
}
</script>

<template>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="loading && members.length === 0" class="muted">正在加载成员…</p>
  <p v-else-if="members.length === 0" class="muted empty">
    还没有学生加入。让学生登录后输入上方 6 位加入码进入课堂。
  </p>
  <ul v-else class="member-list">
    <li v-for="member in members" :key="member.user.userId" class="member">
      <div class="who">
        <strong>{{ member.user.displayName }}</strong>
        <span class="state" :data-state="member.membershipState">{{ MEMBERSHIP_LABEL[member.membershipState] ?? member.membershipState }}</span>
        <span class="presence" :data-online="member.online">{{ member.online ? '在线' : '离线' }}</span>
      </div>
      <div class="when muted">首次加入 {{ formatDateTime(member.joinedAt) }}</div>
      <div v-if="confirming === member.user.userId" class="confirm">
        <label :for="`kick-reason-${member.user.userId}`">移出原因</label>
        <input :id="`kick-reason-${member.user.userId}`" v-model="reason" maxlength="200" />
        <button :disabled="kickingUserId !== ''" @click="submit(member)">确认移出</button>
        <button class="secondary" @click="cancel">取消</button>
      </div>
      <button
        v-else-if="member.membershipState === 'JOINED'"
        class="secondary"
        :disabled="kickingUserId !== ''"
        @click="begin(member)"
      >
        {{ kickingUserId === member.user.userId ? '移出中…' : '移出' }}
      </button>
    </li>
  </ul>
  <button v-if="hasMore" class="secondary load-more" :disabled="loading" @click="emit('loadMore')">
    {{ loading ? '正在加载…' : '加载更多成员' }}
  </button>
</template>

<style scoped>
.empty { padding: 24px 0; }
.member-list { list-style: none; margin: 16px 0 0; padding: 0; display: grid; gap: 10px; }
.member { display: grid; grid-template-columns: 1fr auto; gap: 6px 16px; align-items: center; padding: 14px 18px; border: 1px solid #e2e8e5; border-radius: 10px; background: #fbfcfb; }
.who { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.state { font-size: .8rem; padding: 1px 8px; border-radius: 999px; background: #e8f0ec; color: #246454; }
.state[data-state='LEFT'] { background: #eceae6; color: #6b6155; }
.state[data-state='KICKED'] { background: #f6e4e2; color: #8a3b34; }
.presence { font-size: .8rem; color: #6b7a76; }
.presence[data-online='true'] { color: #1f7a4d; font-weight: 600; }
.when { grid-column: 1; font-size: .82rem; }
.confirm { grid-column: 1 / -1; display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding-top: 8px; border-top: 1px dashed #d8e0dc; }
.confirm label { margin: 0; font-size: .85rem; }
.confirm input { flex: 1; min-width: 180px; padding: 7px 10px; }
.load-more { margin-top: 12px; }
</style>
