<script setup lang="ts">
import { computed, ref, onMounted } from 'vue'
import * as api from '../api/requests'
import { isVersionConflict, teacherFailureText } from '../api/errors'
import { collectPages, write } from '../state/teaching'

const emit = defineEmits<{ choose:[question:api.Question] }>()
const points = ref<api.KnowledgePoint[]>([])
const point = ref('')
const filter = ref('')
const archived = ref(false)
const list = ref<api.Question[]>([])
const busy = ref(false)
const notice = ref('')
const error = ref('')
const listError = ref('')
const editing = ref<api.Question>()
const form = ref<api.QuestionWrite>()
const types = { SINGLE:'单选', MULTIPLE:'多选', TRUE_FALSE:'判断' }
const visible = computed(() => list.value.filter(q => !filter.value || q.question.knowledgePointId === filter.value))
let generation = 0

async function refresh() {
  const id = ++generation
  listError.value = ''
  list.value = []
  const query = { archived: archived.value, limit: 100 }
  try {
    const rows = await collectPages(cursor => api.listQuestions({...query,cursor}))
    if (id === generation) list.value = rows.filter(q => q.archived === query.archived)
  } catch (e) {
    if (id === generation) listError.value = '题库暂不可用 · ' + teacherFailureText(e)
  }
}

async function run(task:()=>Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try { await task() }
  catch (e) {
    error.value = teacherFailureText(e)
    if (isVersionConflict(e)) {
      await refresh()
      error.value = '题目版本已变化，已刷新列表。请核对后重新选择修订。'
    }
  } finally { busy.value = false }
}

onMounted(() => {
  void run(async () => { points.value = (await api.listKnowledgePoints()).items })
  void refresh()
})

function addPoint() {
  const body = {name:point.value.trim()}
  if (!body.name) return
  void run(async () => {
    const item = await write('point', body, key => api.createKnowledgePoint(body,key))
    points.value.push(item)
    filter.value = item.knowledgePointId
    if (form.value) form.value.knowledgePointId = filter.value
    point.value = ''
    notice.value = '已添加知识点'
  })
}

function edit(item?:api.Question) {
  editing.value = item
  form.value = item ? JSON.parse(JSON.stringify(item.question)) : {
    knowledgePointId:filter.value || points.value[0]?.knowledgePointId || '',
    type:'SINGLE', stem:'', explanation:'', correctOptionIds:[],
    options:[{optionId:'a',text:''},{optionId:'b',text:''}]
  }
  notice.value = error.value = ''
}

function resetOptions() {
  const q = form.value!
  q.correctOptionIds = []
  q.options = q.type === 'TRUE_FALSE' ? [{optionId:'true',text:'正确'},{optionId:'false',text:'错误'}]
    : [{optionId:'a',text:''},{optionId:'b',text:''}]
}

function addOption() {
  const options = form.value!.options
  const id = [...'abcdef'].find(id => !options.some(o => o.optionId === id))
  if (id) options.push({optionId:id, text:''})
}

function removeOption(id:string) {
  const q = form.value!
  q.options = q.options.filter(o => o.optionId !== id)
  q.correctOptionIds = q.correctOptionIds.filter(v => v !== id)
}

function save() {
  const q = form.value!
  const old = editing.value
  if (!q.stem.trim() || q.options.some(o => !o.text.trim()) || !q.correctOptionIds.length) {
    error.value = '请填写题干和选项，并勾选正确答案'
    return
  }
  void run(async () => {
    const saved = old
      ? await write('edit:'+old.questionId, {expectedVersion:old.version,question:q},
          key => api.updateQuestion(old.questionId,{expectedVersion:old.version,question:q},key))
      : await write('create-question', q, key => api.createQuestion(q,key))
    form.value = undefined
    filter.value = saved.question.knowledgePointId
    archived.value = false
    notice.value = '已保存题目 · 版本 '+saved.version
    await refresh()
  })
}

function archive(item:api.Question) {
  if (!window.confirm('归档后无法继续选用此题，确认归档？')) return
  void run(async () => {
    await write('archive:'+item.questionId,item.version,key => api.archiveQuestion(item.questionId,item.version,key))
    if (editing.value?.questionId === item.questionId) form.value = undefined
    await refresh()
  })
}
</script>

<template>
  <div class="line">
    <select v-model="filter" aria-label="按知识点筛选">
      <option value="">全部知识点</option>
      <option v-for="p in points" :key="p.knowledgePointId" :value="p.knowledgePointId">{{ p.name }}</option>
    </select>
    <form class="line" @submit.prevent="addPoint">
      <input v-model.trim="point" aria-label="新知识点" maxlength="80" placeholder="新知识点" required>
      <button class="secondary" :disabled="busy">添加知识点</button>
    </form>
    <button :disabled="busy" @click="edit()">新建题目</button>
  </div>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="notice" role="status">{{ notice }}</p>
  <form v-if="form" @submit.prevent="save">
    <fieldset :disabled="busy">
      <legend>{{ editing ? '修订题目 · 版本 '+editing.version : '新建题目' }}</legend>
      <div class="line">
        <select v-model="form.knowledgePointId" required aria-label="所属知识点">
          <option disabled value="">请选择知识点</option>
          <option v-for="p in points" :key="p.knowledgePointId" :value="p.knowledgePointId">{{ p.name }}</option>
        </select>
        <select v-model="form.type" aria-label="题型" @change="resetOptions">
          <option v-for="(label,id) in types" :key="id" :value="id">{{ label }}</option>
        </select>
      </div>
      <label>题干<textarea v-model.trim="form.stem" maxlength="2000" required /></label>
      <p class="muted">勾选正确答案</p>
      <div v-for="o in form.options" :key="o.optionId" class="line">
        <input v-if="form.type==='MULTIPLE'" v-model="form.correctOptionIds" type="checkbox" :value="o.optionId" :aria-label="'正确选项 '+o.optionId">
        <input v-else type="radio" name="correct" :checked="form.correctOptionIds.includes(o.optionId)"
          :aria-label="'正确选项 '+o.optionId" @change="form.correctOptionIds=[o.optionId]">
        <span>{{ o.optionId }}</span>
        <input v-model.trim="o.text" class="grow" :aria-label="'选项 '+o.optionId" required maxlength="500" :readonly="form.type==='TRUE_FALSE'">
        <button v-if="form.options.length>2" type="button" class="secondary" @click="removeOption(o.optionId)">移除</button>
      </div>
      <button v-if="form.type!=='TRUE_FALSE' && form.options.length<6" type="button" class="secondary" @click="addOption">添加选项</button>
      <label>解析<textarea v-model.trim="form.explanation" maxlength="2000" /></label>
      <button>保存题目</button>
      <button class="secondary" type="button" @click="form=undefined">取消</button>
    </fieldset>
  </form>
  <div class="line">
    <label><input type="checkbox" v-model="archived" @change="refresh"> 查看归档</label>
    <button class="secondary" @click="refresh">刷新题库</button>
  </div>
  <p v-if="listError" class="error">{{ listError }}</p>
  <p v-else-if="!visible.length" class="muted">暂无匹配的题目</p>
  <article v-for="q in visible" :key="q.questionId">
    <details>
      <summary>{{ types[q.question.type] }} · v{{ q.version }}　{{ q.question.stem }}</summary>
      <p v-for="o in q.question.options" :key="o.optionId">{{ o.optionId }}　{{ o.text }} {{ q.question.correctOptionIds.includes(o.optionId) ? '✓' : '' }}</p>
      <p>{{ q.question.explanation }}</p>
    </details>
    <div v-if="!q.archived" class="line">
      <button :disabled="busy" @click="emit('choose',q)">选入课堂</button>
      <button class="secondary" :disabled="busy" @click="edit(q)">修订</button>
      <button class="secondary" :disabled="busy" @click="archive(q)">归档</button>
    </div>
  </article>
</template>
