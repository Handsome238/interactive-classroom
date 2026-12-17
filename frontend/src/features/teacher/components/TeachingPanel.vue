<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import * as api from '../api/requests'
import { teacherFailureText, isVersionConflict } from '../api/errors'
import { canRetest, collectPages, percent, write } from '../state/teaching'
import { ROUND_STATE_LABEL, formatDateTime } from '../state/labels'
import QuestionBank from './QuestionBank.vue'
import StatisticsView from './StatisticsView.vue'

const props = defineProps<{room:api.Room, snapshot:api.Snapshot|null, signalStats?:api.Statistics, answerSeq:string, revision:number}>()
const emit = defineEmits<{refresh:[], painted:[seq:string]}>()
const id = props.room.roomId
const tab = ref('轮次与统计')
const tabs = ['轮次与统计','知识点与题库','诊断与二测','监控看板']
const rounds = ref<api.Round[]>([])
const selected = ref('')
const selectable = computed(() => rounds.value.filter(r => props.room.state !== 'ENDED' || r.state !== 'OPEN'))
const current = computed(() => selectable.value.find(r => r.roundId === selected.value))
const draft = ref<api.Question>()
const source = ref('')
const seconds = ref(60)
const shuffle = ref(false)
const busy = ref(false)
const error = ref('')
const roundError = ref('')
const diagnosisLabel = { INSUFFICIENT:'样本不足', REVIEW:'建议复习', CONSOLIDATE:'建议巩固', STABLE:'掌握稳定' }
const diagnostics = ref<api.Diagnostics>()
const board = ref<api.Observability>()
const comparison = ref<api.RetestComparison>()
const sources = computed(() => draft.value ? rounds.value.filter(r => canRetest(r,draft.value!,rounds.value)) : [])
let generation = 0

function merge(round:api.Round) {
  const index = rounds.value.findIndex(r => r.roundId === round.roundId)
  if (index < 0) rounds.value.unshift(round)
  else if (rounds.value[index].version <= round.version) rounds.value[index] = round
}

async function refreshRounds() {
  const token = ++generation
  try {
    const rows = await collectPages(cursor => api.listRounds(id,{cursor,limit:100}))
    if (token !== generation) return
    for (const row of [...rows].reverse()) merge(row)
    if (!current.value) selected.value = selectable.value[0]?.roundId ?? ''
    roundError.value = ''
  } catch(e) {
    if (token === generation) roundError.value = '轮次列表暂不可用 · '+teacherFailureText(e)
  }
}

watch(() => props.snapshot?.activeRound, (r,old) => {
  if (r) {
    merge(r)
    if (!selected.value || r.roundId !== old?.roundId) selected.value = r.roundId
  }
}, {immediate:true})
watch(() => props.revision, refreshRounds, {immediate:true})
watch(selected, () => { comparison.value = undefined })

async function run(fn:()=>Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await fn() }
  catch (e) {
    if (isVersionConflict(e)) {
      await refreshRounds()
      emit('refresh')
    }
    error.value = teacherFailureText(e)
  } finally { busy.value = false }
}

function open(name:string) {
  tab.value = name
  error.value = ''
  if (name === tabs[2]) void run(async () => { diagnostics.value = await api.readDiagnostics(id) })
  if (name === tabs[3]) void run(async () => { board.value = await api.readObservability(id) })
  if (name === tabs[0]) void refreshRounds()
}

function choose(q:api.Question, retest=false) {
  if (q.archived) throw new Error('题目已归档')
  draft.value = q
  source.value = retest ? sources.value[0]?.roundId ?? '' : ''
  tab.value = tabs[0]
}

function create() {
  const q = draft.value!
  if (source.value && !sources.value.some(r => r.roundId === source.value)) {
    error.value = '请重新选择已公布的同知识点原轮次'
    return
  }
  const body = {questionId:q.questionId,questionVersion:q.version,durationSeconds:seconds.value,
    shuffleOptions:shuffle.value,sourceRoundId:source.value || null}
  void run(async () => {
    const r = await write('round:'+id,body,key => api.createRound(id,body,key))
    merge(r)
    selected.value = r.roundId
    draft.value = undefined
    emit('refresh')
  })
}

const actions = {DRAFT:api.openRound, OPEN:api.closeRound, CLOSED:api.revealRound}
const labels = {DRAFT:'发布题目', OPEN:'提前截止', CLOSED:'公布答案'}
function advance(r:api.Round) {
  if (r.state === 'REVEALED') return
  const send = actions[r.state]
  if (!window.confirm('确认'+labels[r.state]+'？')) return
  void run(async () => {
    const result = await write(r.state+':'+r.roundId,r.version,key => send(id,r.roundId,r.version,key))
    merge(result)
    emit('refresh')
  })
}

function preview(questionId:string) {
  void run(async () => {
    const q = await api.getQuestion(questionId)
    if (!rounds.value.some(r => canRetest(r,q,rounds.value))) {
      error.value = '没有可用的配对轮次，请检查原轮次是否已公布、推荐题是否已使用或归档。'
      return
    }
    choose(q,true)
  })
}

function compare(roundId:string) {
  void run(async () => {
    const result = await api.readComparison(id,roundId)
    if (selected.value === roundId) comparison.value = result
  })
}
</script>

<template>
  <section class="teach">
    <nav class="line" aria-label="教学工具">
      <button v-for="name in tabs" :key="name" :class="{secondary:tab!==name}" :aria-pressed="tab===name"
        :disabled="busy" @click="open(name)">{{ name }}</button>
      <RouterLink :to="'/teacher/rooms/'+id+'/replay'">课堂回放 ↗</RouterLink>
    </nav>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <p v-if="busy" role="status">正在处理…</p>
    <div v-show="tab===tabs[0]">
      <form v-if="draft" @submit.prevent="create">
        <fieldset :disabled="busy || room.state==='ENDED'">
          <legend>备题 · 版本 {{ draft.version }}</legend>
          <strong>{{ draft.question.stem }}</strong>
          <p v-for="o in draft.question.options" :key="o.optionId">{{ o.optionId }}　{{ o.text }}</p>
          <div class="line">
            <label>答题时长（秒）<input type="number" min="10" max="1800" required v-model.number="seconds"></label>
            <label><input type="checkbox" v-model="shuffle"> 打乱选项</label>
            <label>测验类型
              <select v-model="source">
                <option value="">常规测验</option>
                <option v-for="r in sources" :key="r.roundId" :value="r.roundId">二测 · {{ r.stem }} · {{ formatDateTime(r.openedAt) }}</option>
              </select>
            </label>
          </div>
          <button>创建轮次</button>
        </fieldset>
        <button type="button" class="secondary" @click="draft=undefined">取消备题</button>
      </form>
      <div class="line">
        <select v-if="selectable.length" v-model="selected" class="grow" aria-label="选择轮次">
          <option v-for="r in selectable" :key="r.roundId" :value="r.roundId">
            {{ ROUND_STATE_LABEL[r.state] }} · {{ r.stem }} · {{ formatDateTime(r.openedAt) }}
          </option>
        </select>
        <button v-if="room.state!=='ENDED'" :disabled="busy" @click="open(tabs[1])">从题库选题</button>
        <button class="secondary" @click="refreshRounds">刷新轮次</button>
      </div>
      <p v-if="roundError" class="error">{{ roundError }}</p>
      <template v-if="current">
        <h3>{{ current.stem }}</h3>
        <ol v-if="current.state==='DRAFT'">
          <li v-for="o in current.options" :key="o.optionId">{{ o.text }}</li>
        </ol>
        <p v-if="current.state==='REVEALED' && current.solution">
          正确答案 {{ current.solution.correctOptionIds.join('、') }}　{{ current.solution.explanation }}
        </p>
        <p class="muted">{{ ROUND_STATE_LABEL[current.state] }} · {{ current.durationSeconds }} 秒 · 截止 {{ formatDateTime(current.deadlineAt) }}</p>
        <button v-if="current.state!=='REVEALED'" :disabled="busy || (current.state!=='CLOSED' && room.state!=='RUNNING')" @click="advance(current)">
          {{ labels[current.state] }}
        </button>
        <StatisticsView v-if="current.state!=='DRAFT'" :key="current.roundId" :round="current"
          :snapshot="snapshot" :pushed="signalStats" :answer-seq="answerSeq" :visible="tab===tabs[0]" @painted="emit('painted',$event)" />
        <button v-if="current.sourceRoundId && current.state==='REVEALED'" :disabled="busy" @click="compare(current.roundId)">比较两次测验</button>
        <article v-if="comparison">
          <strong>共同作答 {{ comparison.matchedCount }} 人 · {{ percent(comparison.beforeRate) }} → {{ percent(comparison.afterRate) }}</strong>
          <p>{{ comparison.changePercentagePoints == null ? '尚无共同样本' : '变化 '+Number(comparison.changePercentagePoints.toFixed(2))+' 个百分点' }}</p>
          {{ comparison.interpretation }}
        </article>
      </template>
      <p v-else-if="!roundError" class="muted">暂无可展示的轮次</p>
    </div>
    <KeepAlive><QuestionBank v-if="tab===tabs[1]" @choose="choose" /></KeepAlive>
    <div v-if="tab===tabs[2] && diagnostics">
      <p class="muted">仅统计已公布的轮次 · 规则 {{ diagnostics.ruleVersion }} · {{ formatDateTime(diagnostics.generatedAt) }}</p>
      <p v-if="!diagnostics.items.length">尚无样本</p>
      <article v-for="point in diagnostics.items" :key="point.knowledgePointId">
        <strong>{{ point.name }} · 正确率 {{ percent(point.correctRate) }}</strong>
        <p>{{ point.roundCount }} 轮 · {{ point.participantCount }} 人 · {{ point.correctCount }} / {{ point.responseCount }} 份正确</p>
        <p>{{ diagnosisLabel[point.status] }} · {{ point.reason }}</p>
        <button v-for="(qid,i) in point.recommendedQuestionIds" :key="qid" :disabled="busy" @click="preview(qid)">预览推荐题 {{ i+1 }}</button>
      </article>
    </div>
    <div v-if="tab===tabs[3] && board">
      <p class="muted">采样于 {{ formatDateTime(board.generatedAt) }} · 序号 {{ board.lastCommittedSeq }}</p>
      <p>健康实例 {{ board.healthyAppInstances }}　在线学生 {{ board.onlineStudents }}　待投递 {{ board.pendingOutbox }}　最早积压 {{ board.oldestPendingAgeMs }} ms</p>
      <div class="metrics">
        <article v-for="(m,label) in {'作答展示':board.answerToRender,'举手提示':board.handToRender,'连接恢复':board.recovery}" :key="label">
          {{ label }} · P99 <strong>{{ m.p99Ms == null ? '尚无样本' : m.p99Ms+' ms' }}</strong>
          <small>{{ m.sampleCount }} 个样本</small>
        </article>
      </div>
      <button class="secondary" :disabled="busy" @click="open(tab)">刷新看板</button>
    </div>
  </section>
</template>

<style>
.teach { border:1px solid #d8e0dc; border-radius:12px; margin:20px 0; padding:clamp(12px,3vw,24px); background:white; overflow-wrap:anywhere }
.teach .line { display:flex; flex-wrap:wrap; align-items:center; gap:10px; margin:12px 0 }
.teach .grow { flex:1; min-width:100px }
.teach nav { padding-bottom:14px; border-bottom:1px solid #dae4df }
.teach a { color:#246454; margin-left:auto; font-weight:600 }
.teach button { width:auto; margin:0; padding:8px 14px }
.teach input,.teach select,.teach textarea { width:auto; max-width:100%; padding:8px; border:1px solid #9caca6; border-radius:6px; font:inherit; background:white }
.teach textarea { display:block; width:100% }
.teach label,.teach input { display:inline-block; margin:0 }
.teach input[type=checkbox],.teach input[type=radio],.teach progress { accent-color:#246454 }
.teach fieldset { min-width:0; padding:18px; border:1px solid #a6c8bd; border-radius:10px; display:grid; gap:12px }
.teach article { border-top:1px solid #dae4df; padding:14px 0 }
.teach summary { cursor:pointer }
.teach .metrics { display:grid; grid-template-columns:repeat(auto-fit,minmax(130px,1fr)); gap:12px; margin:18px 0 }
.teach .metrics article { background:#f1f7f4; padding:16px; border:0; border-radius:8px }
.teach .metrics strong { display:block; font-size:1.45rem; font-variant-numeric:tabular-nums; color:#185b49 }
</style>
