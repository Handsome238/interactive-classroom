#!/usr/bin/env node
// B 模块冒烟：知识点(G) → 建题(B) → 建课堂/加入(A) → 建轮次/发题(B) → 作答(B) → 统计(B) → 截止/公布(B)
// 覆盖联调样例 1「先跑一堂小课」：5 人全答、3 人答对；第 6 人开题后加入，能看题不能作答。
// 用法（仓库根目录）：
//   node tools/smoke-answers.mjs [--base http://127.0.0.1:18080] [--students 5]
// 账号：teacher01 / student01..N；密码取 .env 的 SEED_TEACHER_PASSWORD / SEED_STUDENT_PASSWORD。
// 需要后端以 SEED_ENABLED=true、SEED_STUDENT_COUNT>=students+1 启动。
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0'

import { randomUUID } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync, mkdirSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const argv = process.argv.slice(2)
const option = (name, fallback) => {
  const index = argv.indexOf('--' + name)
  return index >= 0 && argv[index + 1] ? argv[index + 1] : fallback
}
const base = option('base', 'https://localhost:8443').replace(/\/$/, '')
const studentCount = Number(option('students', 5))

function loadEnv() {
  const file = resolve(root, '.env')
  const fromFile = existsSync(file)
    ? Object.fromEntries(readFileSync(file, 'utf8').split(/\r?\n/).filter(line => line && !line.startsWith('#') && line.includes('='))
        .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]))
    : {}
  return { ...fromFile, ...process.env }
}

const env = loadEnv()
const teacherPassword = env.SEED_TEACHER_PASSWORD
const studentPassword = env.SEED_STUDENT_PASSWORD
if (!teacherPassword || !studentPassword) fail('缺少 .env 的 SEED_TEACHER_PASSWORD / SEED_STUDENT_PASSWORD，先运行 node tools/init-env.mjs')

let failed = 0
function fail(message) { console.error('FAIL: ' + message); process.exit(1) }
function check(condition, message, detail) {
  if (condition) { console.log(`  [通过] ${message}${detail ? '  — ' + detail : ''}`); return true }
  failed++; console.log(`  [失败] ${message}${detail ? '  — ' + detail : ''}`); return false
}

class Session {
  constructor() { this.cookies = new Map(); this.csrf = null }
  cookieHeader() { return [...this.cookies].map(([name, value]) => `${name}=${value}`).join('; ') }
  async call(method, path, { body, headers = {} } = {}) {
    const requestHeaders = { Accept: 'application/json', ...headers }
    if (this.cookies.size > 0) requestHeaders.Cookie = this.cookieHeader()
    if (this.csrf) requestHeaders['X-CSRF-Token'] = this.csrf
    let payload
    if (body !== undefined) { payload = JSON.stringify(body); requestHeaders['Content-Type'] = 'application/json' }
    const response = await fetch(base + path, { method, headers: requestHeaders, body: payload })
    const list = typeof response.headers.getSetCookie === 'function' ? response.headers.getSetCookie() : []
    for (const raw of list) {
      const pair = raw.split(';')[0]
      const separator = pair.indexOf('=')
      if (separator > 0) this.cookies.set(pair.slice(0, separator), pair.slice(separator + 1))
    }
    const text = await response.text()
    let json = null
    try { json = text ? JSON.parse(text) : null } catch { json = null }
    return { status: response.status, json, text }
  }
  async login(username, password) {
    const csrf = await this.call('GET', '/api/v1/auth/csrf')
    if (csrf.status !== 200) fail(`CSRF 获取失败 HTTP ${csrf.status}`)
    this.csrf = csrf.json.data.csrfToken
    const response = await this.call('POST', '/api/v1/auth/login', { body: { username, password } })
    if (response.status !== 200) fail(`${username} 登录失败 HTTP ${response.status} ${response.text}`)
    this.csrf = response.json.data.csrfToken ?? this.csrf
    return this
  }
  get(path) { return this.call('GET', path) }
  post(path, body) { return this.call('POST', path, { body, headers: { 'Idempotency-Key': randomUUID() } }) }
  put(path, body) { return this.call('PUT', path, { body, headers: { 'Idempotency-Key': randomUUID() } }) }
  postWithKey(path, body, key) { return this.call('POST', path, { body, headers: { 'Idempotency-Key': key } }) }
}

const teacher = await new Session().login('teacher01', teacherPassword)
console.log(`教师登录成功 ${base}`)

// 1. 知识点由 G 的 API-06 创建（不再用测试夹具插库）
const knowledge = await teacher.post('/api/v1/knowledge-points', {
  name: `B 冒烟知识点-${Date.now() % 100000}`, description: 'smoke-answers 自动创建'
})
check(knowledge.status === 201, 'API-06 创建知识点', `HTTP ${knowledge.status}`)
const knowledgePointId = knowledge.json.data.knowledgePointId

// 2. 建题：单选，正确答案 opt_a
const question = await teacher.post('/api/v1/questions', {
  type: 'SINGLE', stem: '冒烟题：哪种机制保证同一学生同一轮只有一条正式答案？',
  options: [{ optionId: 'opt_a', text: '数据库唯一约束' }, { optionId: 'opt_b', text: '前端按钮置灰' }],
  correctOptionIds: ['opt_a'], explanation: '唯一约束在所有实例之间生效。', knowledgePointId
})
check(question.status === 201, 'API-08 创建题目', `version=${question.json?.data?.version}`)
const questionId = question.json.data.questionId

// 3. 课堂：建、开课
const room = await teacher.post('/api/v1/rooms', { title: `B 冒烟课堂-${Date.now() % 100000}`, capacity: 8 })
check(room.status === 201, 'API-12 创建课堂')
const roomId = room.json.data.roomId
const joinCode = room.json.data.joinCode
const started = await teacher.post(`/api/v1/rooms/${roomId}/start`, { expectedVersion: 1 })
check(started.status === 200, 'API-16 开始课堂')

// 4. 5 名学生登录并加入
const students = []
for (let i = 1; i <= studentCount; i++) {
  const session = await new Session().login(`student${String(i).padStart(2, '0')}`, studentPassword)
  const joined = await session.call('POST', '/api/v1/memberships', { body: { joinCode }, headers: { 'Idempotency-Key': randomUUID() } })
  if (joined.status !== 200) fail(`student${i} 加入失败 HTTP ${joined.status} ${joined.text}`)
  students.push(session)
}
console.log(`  ${studentCount} 名学生已加入，加入码 ${joinCode}`)

// 5. 建轮次、开题
const round = await teacher.post(`/api/v1/rooms/${roomId}/rounds`, {
  questionId, questionVersion: 1, durationSeconds: 600, shuffleOptions: true, sourceRoundId: null
})
check(round.status === 201, 'API-23 创建轮次')
const roundId = round.json.data.roundId
const opened = await teacher.post(`/api/v1/rooms/${roomId}/rounds/${roundId}/open`, { expectedVersion: 1 })
check(opened.status === 200 && opened.json.data.eligibleCount === studentCount, 'API-26 发布题目并冻结名单',
  `eligibleCount=${opened.json?.data?.eligibleCount}`)

// 6. 学生读取个人视图（选项按个人冻结顺序）并提交：前 3 人答对，后 2 人答错
const receipts = []
for (let i = 0; i < students.length; i++) {
  const view = await students[i].get(`/api/v1/rooms/${roomId}/rounds/${roundId}`)
  check(view.status === 200 && view.json.data.solution === null, `student${i + 1} 个人视图（未公布无答案）`)
  check(view.json.data.options.length === 2 && view.json.data.eligible === true, `student${i + 1} 选项齐全且本轮有资格`)
  const selected = i < 3 ? 'opt_a' : 'opt_b'
  const submitted = await students[i].call('POST', `/api/v1/rooms/${roomId}/rounds/${roundId}/answers`,
    { body: { selectedOptionIds: [selected] }, headers: { 'Idempotency-Key': randomUUID() } })
  check(submitted.status === 201 && submitted.json.data.isCorrect === null, `student${i + 1} 提交答案`,
    `roomSeq=${submitted.json?.data?.roomSeq}`)
  receipts.push({ roundId, answerId: submitted.json.data.answerId, selected, roomSeq: submitted.json.data.roomSeq })
}

// 7. 幂等与截止：同一学生用原键重放只返回原回执
const replayKey = randomUUID()
const first = await students[0].call('POST', `/api/v1/rooms/${roomId}/rounds/${roundId}/answers`,
  { body: { selectedOptionIds: ['opt_a'] }, headers: { 'Idempotency-Key': replayKey } })
check(first.status === 200 && first.json.data.answerId === receipts[0].answerId, '逻辑重复提交返回原回执')

// 8. 教师统计：5 人全答、3 人答对 → 参与率 1.0、正确率 0.6
const stats = await teacher.get(`/api/v1/rooms/${roomId}/rounds/${roundId}/statistics`)
const data = stats.json?.data
check(stats.status === 200 && data.submittedCount === studentCount, 'API-31 统计：提交人数', `submitted=${data?.submittedCount}`)
check(data.correctCount === 3 && data.correctRate === 0.6, '统计：正确人数与正确率', `correct=${data?.correctCount} rate=${data?.correctRate}`)
check(data.participationRate === 1 && data.unansweredCount === 0, '统计：参与率与未答人数')
check(data.optionCounts.reduce((sum, item) => sum + item.count, 0) === studentCount, '统计：选项次数之和')
check(data.throughSeq !== null && data.freshness === 'LIVE', '统计携带覆盖序号', `throughSeq=${data?.throughSeq}`)

// 9. 第 6 人开题后加入：能看题、不能作答
const late = await new Session().login(`student${String(studentCount + 1).padStart(2, '0')}`, studentPassword)
const lateJoin = await late.call('POST', '/api/v1/memberships', { body: { joinCode }, headers: { 'Idempotency-Key': randomUUID() } })
check(lateJoin.status === 200, '开题后加入仍可进入课堂')
const lateView = await late.get(`/api/v1/rooms/${roomId}/rounds/${roundId}`)
check(lateView.status === 200 && lateView.json.data.eligible === false, '后加入者能看到本题但没有本轮资格')
const lateSubmit = await late.call('POST', `/api/v1/rooms/${roomId}/rounds/${roundId}/answers`,
  { body: { selectedOptionIds: ['opt_a'] }, headers: { 'Idempotency-Key': randomUUID() } })
check(lateSubmit.status === 403 && lateSubmit.json.code === 'NOT_ELIGIBLE', '后加入者作答被拒')

// 10. 截止并公布：学生能看到判分，公布前看不到
const closed = await teacher.post(`/api/v1/rooms/${roomId}/rounds/${roundId}/close`, { expectedVersion: 2 })
check(closed.status === 200 && closed.json.data.state === 'CLOSED', 'API-27 提前截止')
const revealed = await teacher.post(`/api/v1/rooms/${roomId}/rounds/${roundId}/reveal`, { expectedVersion: 3 })
check(revealed.status === 200 && revealed.json.data.state === 'REVEALED', 'API-28 公布答案')
const mine = await students[0].get(`/api/v1/rooms/${roomId}/rounds/${roundId}/answers/me`)
check(mine.status === 200 && mine.json.data.answer.isCorrect === true, '公布后学生查到本人判分')
const afterReveal = await students[0].get(`/api/v1/rooms/${roomId}/rounds/${roundId}`)
check(afterReveal.json.data.solution?.correctOptionIds?.[0] === 'opt_a', '公布后学生可见标准答案')

// 11. 真实二次测验（B 建轮次 + G 的诊断/比较）：同知识点新题，原 5 人中 4 人答对 + 新同学答对
const retestQuestion = await teacher.post('/api/v1/questions', {
  type: 'SINGLE', stem: '二测题：答案返回成功回执的前提是什么？',
  options: [{ optionId: 'opt_a', text: '数据库事务已提交' }, { optionId: 'opt_b', text: '消息已推送' }],
  correctOptionIds: ['opt_a'], explanation: '推送可以延迟，回执只能来自已提交事务。', knowledgePointId
})
check(retestQuestion.status === 201, '二次测验：创建同知识点新题')
const retestQuestionId = retestQuestion.json.data.questionId
const retestRound = await teacher.post(`/api/v1/rooms/${roomId}/rounds`, {
  questionId: retestQuestionId, questionVersion: 1, durationSeconds: 600,
  shuffleOptions: true, sourceRoundId: roundId
})
check(retestRound.status === 201 && retestRound.json.data.sourceRoundId === roundId, 'API-23 创建二次测验轮次')
const retestRoundId = retestRound.json.data.roundId
const retestOpened = await teacher.post(`/api/v1/rooms/${roomId}/rounds/${retestRoundId}/open`, { expectedVersion: 1 })
check(retestOpened.json?.data?.eligibleCount === studentCount + 1, '二测开题冻结 6 人',
  `eligibleCount=${retestOpened.json?.data?.eligibleCount}`)

// 原 5 人：前 4 人答对、第 5 人答错；6 号新同学答对 → 配对 5 人 60%→80%，全班 6 人中 5 人答对
const everyone = [...students, late]
for (let i = 0; i < everyone.length; i++) {
  const selected = i === 4 ? 'opt_b' : 'opt_a'
  const submitted = await everyone[i].call('POST', `/api/v1/rooms/${roomId}/rounds/${retestRoundId}/answers`,
    { body: { selectedOptionIds: [selected] }, headers: { 'Idempotency-Key': randomUUID() } })
  if (check(submitted.status === 201, `二测 student${i + 1} 提交`)) {
    const { answerId, roomSeq } = submitted.json.data
    receipts.push({ roundId: retestRoundId, answerId, selected, roomSeq })
  }
}
await teacher.post(`/api/v1/rooms/${roomId}/rounds/${retestRoundId}/close`, { expectedVersion: 2 })
await teacher.post(`/api/v1/rooms/${roomId}/rounds/${retestRoundId}/reveal`, { expectedVersion: 3 })
const comparison = await teacher.get(`/api/v1/rooms/${roomId}/rounds/${retestRoundId}/comparison`)
const compared = comparison.json?.data
check(comparison.status === 200 && compared?.matchedCount === studentCount, 'API-45 配对样本只取两轮都作答的人',
  `matchedCount=${compared?.matchedCount}`)
check(compared?.beforeRate === 0.6 && compared?.afterRate === 0.8 && compared?.changePercentagePoints === 20,
  '二测比较：60% → 80%，提高 20 个百分点',
  `before=${compared?.beforeRate} after=${compared?.afterRate} change=${compared?.changePercentagePoints}`)

// 12. 教师诊断（G 的 API-44）：只用已公布轮次，样本与正确率可核对
const diagnostics = await teacher.get(`/api/v1/rooms/${roomId}/diagnostics`)
const item = diagnostics.json?.data?.items?.find(entry => entry.knowledgePointId === knowledgePointId)
check(diagnostics.status === 200 && item !== undefined, 'API-44 诊断包含本知识点')
check(item?.roundCount === 2 && item?.responseCount === 11, '诊断只统计已公布两轮：样本 11',
  `roundCount=${item?.roundCount} responseCount=${item?.responseCount} correct=${item?.correctCount} rate=${item?.correctRate}`)
check(typeof item?.correctRate === 'number' && Math.abs(item.correctRate - 8 / 11) < 0.0001, '诊断正确率与作答事实一致',
  `status=${item?.status}`)

// 13. 供 E/F/G 使用的样例标识
const sample = {
  roomId, joinCode, roundId, questionId, knowledgePointId, teacher: 'teacher01',
  retestRoundId, retestQuestionId,
  students: Array.from({ length: studentCount }, (_, i) => `student0${i + 1}`),
  correctOptionId: 'opt_a',
  expected: {
    round1: { submittedCount: studentCount, correctCount: 3, correctRate: 0.6, participationRate: 1 },
    round2: { submittedCount: studentCount + 1, correctCount: 5, matchedCount: 5, beforeRate: 0.6, afterRate: 0.8 }
  },
  receipts,
  generatedAt: new Date().toISOString()
}
mkdirSync(resolve(root, 'artifacts'), { recursive: true })
writeFileSync(resolve(root, 'artifacts', 'sample-classroom.json'), JSON.stringify(sample, null, 2))
console.log('\n样例课堂：')
console.log(JSON.stringify(sample, null, 2))
console.log(`\n结果：${failed === 0 ? '全部通过' : failed + ' 项失败'}`)
process.exit(failed === 0 ? 0 : 1)

