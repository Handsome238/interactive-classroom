<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { listRoundAnswers, readStatistics, type Round, type Snapshot, type Statistics, type AnswerPage } from '../api/requests'
import { newer, percent } from '../state/teaching'
import { teacherFailureText } from '../api/errors'
import { formatDateTime } from '../state/labels'

const props = defineProps<{round:Round,snapshot:Snapshot|null,pushed?:Statistics,answerSeq:string,visible:boolean}>()
const emit = defineEmits<{painted:[seq:string]}>()
const stats = ref<Statistics>()
const error = ref('')
const detailsError = ref('')
const answers = ref<AnswerPage['items']>([])
const cursor = ref<string|null>(null)
const expanded = ref(false)
const pending = ref(false)
const {roomId,roundId} = props.round
const minimum = computed(() => {
  if (props.snapshot?.activeRound?.roundId !== roundId) return '0'
  const seq = props.snapshot.throughSeq
  return BigInt(seq) > BigInt(props.answerSeq) ? seq : props.answerSeq
})
let timer:number|undefined
let disposed = false
let loading = false

function accept(value?:Statistics|null) {
  if (value?.roundId === roundId && newer(stats.value,value)) {
    stats.value = value
    error.value = ''
  }
}

async function refresh() {
  if (loading) return
  loading = true
  const seq = minimum.value
  try {
    const result = await readStatistics(roomId, roundId, seq === '0' ? undefined : seq)
    if (result.roundId !== roundId) throw new Error('统计轮次不一致')
    accept(result)
    if (BigInt(stats.value?.throughSeq ?? '0') < BigInt(seq)) error.value = '统计尚未追上当前作答，请刷新'
  } catch(e) { error.value = teacherFailureText(e) }
  finally {
    loading = false
    if (!disposed && seq !== minimum.value) schedule()
  }
}

function schedule() {
  if (timer !== undefined) return
  timer = window.setTimeout(() => {
    timer = undefined
    if (!stats.value || BigInt(stats.value.throughSeq) < BigInt(minimum.value)) void refresh()
  }, 180)
}

watch(() => props.snapshot, s => {
  accept(s?.statistics)
  if (s?.activeRound?.roundId === roundId) schedule()
}, {immediate:true})
watch(() => props.pushed, accept, {immediate:true})
watch(minimum,schedule,{immediate:true})
watch(() => props.round.state, () => { void refresh(); if (expanded.value) void details() })
watch([stats, () => props.visible], () => {
  if (props.visible && stats.value && props.snapshot?.activeRound?.roundId === roundId) emit('painted',stats.value.throughSeq)
}, {flush:'post',immediate:true})
onBeforeUnmount(() => { disposed=true; window.clearTimeout(timer) })

async function details(after?:string) {
  if (pending.value) return
  pending.value = true
  detailsError.value = ''
  try {
    const page = await listRoundAnswers(roomId,roundId,{cursor:after})
    answers.value = after ? [...answers.value,...page.items] : page.items
    cursor.value = page.nextCursor
    expanded.value = true
  } catch(e) { detailsError.value = teacherFailureText(e) }
  finally { pending.value = false }
}
function option(id:string) { return props.round.options.find(o=>o.optionId===id)?.text ?? id }
</script>

<template>
  <div v-if="stats">
    <div class="metrics">
      <article>提交人数 / 可作答人数<strong>{{ stats.submittedCount }} / {{ stats.eligibleCount }}</strong></article>
      <article>参与率<strong>{{ percent(stats.participationRate) }}</strong></article>
      <article>正确率<strong>{{ percent(stats.correctRate) }}</strong></article>
      <article>未作答<strong>{{ stats.unansweredCount }}</strong></article>
    </div>
    <p class="muted">选项次数{{ round.type==='MULTIPLE'?' · 多选题各项合计可能超过提交人数':'' }}</p>
    <div v-for="o in stats.optionCounts" :key="o.optionId" class="line">
      <span class="grow">{{ o.optionId }} · {{ option(o.optionId) }}</span>
      <progress :value="o.count" :max="stats.submittedCount || 1" :aria-label="option(o.optionId)" /> {{ o.count }} 次
    </div>
    <small class="muted">{{ stats.freshness==='LIVE'?'实时统计':'缓存统计' }} · 序号 {{ stats.throughSeq }} · {{ formatDateTime(stats.generatedAt) }}</small>
  </div>
  <p class="error" v-if="error">{{ error }}</p>
  <div class="line">
    <button class="secondary" @click="refresh">刷新统计</button>
    <button class="secondary" :disabled="pending" @click="details()">{{ expanded?'刷新明细':'查看作答明细' }}</button>
    <button class="secondary" v-if="expanded" @click="expanded=false">收起明细</button>
  </div>
  <p v-if="detailsError" class="error">{{ detailsError }}</p>
  <div v-if="expanded">
    <p v-if="!answers.length">尚无作答</p>
    <article v-for="a in answers" :key="a.answer.answerId">
      {{ a.displayName }} · {{ a.answer.selectedOptionIds.map(option).join('、') }} ·
      {{ a.answer.isCorrect==null?'—':a.answer.isCorrect?'正确':'错误' }} · {{ formatDateTime(a.answer.acceptedAt) }}
    </article>
    <button v-if="cursor" :disabled="pending" @click="details(cursor)">加载更多</button>
  </div>
</template>
