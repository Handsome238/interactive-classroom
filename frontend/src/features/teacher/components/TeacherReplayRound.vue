<script setup lang="ts">
import { computed } from 'vue'
import type { ReplayState } from '../../replay/replay-state'
import type { Round } from '../api/requests'
import { ROUND_STATE_LABEL } from '../state/labels'
import { percent } from '../state/teaching'

const props = defineProps<{round:Round, stats:ReplayState['teacherStats']}>()
const counts = computed(() => new Map(props.stats?.optionCounts.map(o => [o.optionId,o.count])))
const types = { SINGLE:'单选题', MULTIPLE:'多选题', TRUE_FALSE:'判断题' }
</script>

<template>
  <section class="history" :data-replay-round="round.roundId" :data-state="round.state">
    <p class="muted">{{ ROUND_STATE_LABEL[round.state] }} · {{ types[round.type] }} · 题目版本 {{ round.questionVersion }}</p>
    <h2>{{ round.stem }}</h2>
    <div v-if="stats" class="totals">
      <span>已作答 <b>{{ stats.submittedCount }} / {{ round.eligibleCount }}</b> 人</span>
      <span>正确 <b>{{ stats.correctCount }}</b> 人</span>
      <span>参与率 <b>{{ percent(round.eligibleCount ? stats.submittedCount / round.eligibleCount : null) }}</b></span>
      <span>正确率 <b>{{ percent(stats.submittedCount ? stats.correctCount / stats.submittedCount : null) }}</b></span>
    </div>
    <ul>
      <li v-for="option in round.options" :key="option.optionId" :data-option="option.optionId">
        <span>{{ option.text }}</span><b>{{ counts.get(option.optionId) ?? '—' }} 次</b>
      </li>
    </ul>
    <template v-if="round.solution">
      <strong>标准答案 · {{ round.state === 'REVEALED' ? '已公布' : '仅教师可见' }}</strong>
      <p>{{ round.options.filter(o => round.solution?.correctOptionIds.includes(o.optionId)).map(o => o.text).join('、') }}</p>
      <p v-if="round.solution.explanation" class="muted">{{ round.solution.explanation }}</p>
    </template>
  </section>
</template>

<style scoped>
.history { background:white; margin-top:18px; padding:20px; border:1px solid #d8e0dc; border-radius:12px; overflow-wrap:anywhere }
.totals { display:flex; flex-wrap:wrap; gap:10px 24px; padding:14px; background:#eef7f3; border-radius:8px }
b, strong { color:#205e4a; font-variant-numeric:tabular-nums }
ul { padding:0 }
li { display:grid; grid-template-columns:1fr auto; gap:12px; padding:10px 0; border-bottom:1px solid #dae4df }
</style>
