// 仅在本机演示环境运行。创建独立课堂，真实切题，浏览器拦截首个 POST 模拟服务不可用。
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { createRequire } from 'node:module'
import { existsSync } from 'node:fs'

const baseURL = process.env.STUDENT_TEST_URL ?? 'https://localhost:8443'
assert.ok(['localhost', '127.0.0.1'].includes(new URL(baseURL).hostname))
if (existsSync('.env')) process.loadEnvFile('.env')
const { SEED_TEACHER_PASSWORD, SEED_STUDENT_PASSWORD, CHROMIUM_PATH } = process.env
assert.ok(SEED_TEACHER_PASSWORD && SEED_STUDENT_PASSWORD, '缺少演示账号密码')
const { chromium } = createRequire(import.meta.url)('playwright')
const browser = await chromium.launch({ executablePath: CHROMIUM_PATH || undefined })
const context = () => browser.newContext({ baseURL, ignoreHTTPSErrors: true })

async function login(client, username, password) {
  const csrf = await (await client.request.get('/api/v1/auth/csrf')).json()
  let token = csrf.data.csrfToken
  async function api(path, body, method = body ? 'POST' : 'GET') {
    const response = await client.request.fetch('/api/v1' + path, {
      method, data: body, headers: { 'X-CSRF-Token': token, 'Idempotency-Key': randomUUID() }
    })
    const json = await response.json()
    assert.equal(json.code, 'OK', path + ' ' + json.code)
    return json.data
  }
  const session = await api('/auth/login', { username, password })
  token = session.csrfToken
  return { api, user: session.user }
}

try {
  const { api: teacher } = await login(await context(), 'teacher01', SEED_TEACHER_PASSWORD)
  const student = await context()
  const first = await login(student, 'student01', SEED_STUDENT_PASSWORD)
  const tag = randomUUID().slice(0, 8)
  const title = '作答恢复-' + tag
  const { roomId, joinCode } = await teacher('/rooms', { title, capacity: 2 })
  const room = '/rooms/' + roomId
  await first.api('/memberships', { joinCode })
  await teacher(room + '/start', { expectedVersion: 1 })
  const { knowledgePointId } = await teacher('/knowledge-points', { name: title })
  const { questionId } = await teacher('/questions', {
    type: 'SINGLE', knowledgePointId, stem: title,
    options: [{ optionId: 'a', text: '甲' }, { optionId: 'b', text: '乙' }],
    correctOptionIds: ['a'], explanation: '选择甲'
  })
  async function draft() {
    const round = await teacher(room + '/rounds', {
      questionId, questionVersion: 1, durationSeconds: 300, shuffleOptions: false, sourceRoundId: null
    })
    return room + '/rounds/' + round.roundId
  }
  const a = await draft(), b = await draft()
  await teacher(a + '/open', { expectedVersion: 1 })
  const page = await student.newPage()
  page.setDefaultTimeout(12000)
  const enter = async () => {
    await page.goto('/student' + room)
    await page.locator('[role="status"][data-connection="online"]').waitFor()
    await page.locator('.round-card input').first().waitFor()
  }
  await enter()
  const choice = page.locator('.round-card input').first()
  await choice.check()
  await page.reload()
  await page.locator('.round-card input:checked').waitFor()
  await page.getByRole('button', { name: '退出', exact: true }).click()
  await page.waitForURL('**/login')
  const second = await login(student, 'student02', SEED_STUDENT_PASSWORD)
  await second.api('/memberships', { joinCode })
  await enter()
  assert.equal(await choice.isChecked(), false)
  console.log('PASS 个人刷新恢复草稿，切换账号不继承')
  await second.api('/auth/logout', undefined, 'POST')
  const current = await login(student, 'student01', SEED_STUDENT_PASSWORD)
  await enter()
  assert.equal(await choice.isChecked(), false)
  const requests = []
  await page.route('**/answers', async route => {
    const req = route.request()
    if (req.method() !== 'POST') return route.continue()
    requests.push(new URL(req.url()).pathname)
    if (requests.length === 1) return route.fulfill({ status: 503, json: { code: 'DEPENDENCY_UNAVAILABLE' } })
    // 第二轮正常落库，但丢弃返回给浏览器的成功响应。
    const saved = await route.fetch()
    assert.equal(saved.status(), 201)
    await route.abort()
  })
  await choice.check()
  const submit = page.locator('.submit-row button')
  await submit.click()
  await page.locator('#round-submit-error').waitFor()
  await teacher(a + '/close', { expectedVersion: 2 })
  await teacher(b + '/open', { expectedVersion: 1 })
  await page.locator('input[name="' + b.split('/').at(-1) + '"]').first().waitFor()
  await page.waitForTimeout(1100)
  assert.deepEqual(requests, ['/api/v1' + a + '/answers'])
  assert.equal((await current.api(b + '/answers/me')).answer, null)
  await page.locator('.round-card input').last().check()
  await submit.click()
  await page.locator('.submitted').waitFor()
  await page.reload()
  await page.locator('.submitted').waitFor()
  assert.deepEqual((await current.api(b + '/answers/me')).answer.selectedOptionIds, ['b'])
  assert.equal(requests.filter(path => path.includes(b)).length, 1)
  console.log('PASS 切题后自动作答 0 次，手动提交成功，响应丢失后找回回执')
  await page.getByRole('button', { name: '离开课堂' }).click()
  const history = page.getByRole('link', { name: title, exact: true })
  await history.click()
  await page.getByRole('heading', { name: title + ' · 回放' }).waitFor()
  await teacher(room + '/members/' + second.user.userId + '/kick', { reason: '验证移出权限' })
  const removed = await context()
  await login(removed, 'student02', SEED_STUDENT_PASSWORD)
  const historyPage = await removed.newPage()
  const loaded = historyPage.waitForResponse(r => new URL(r.url()).pathname === '/api/v1/rooms')
  await historyPage.goto('/student')
  const list = await (await loaded).json()
  assert.equal(list.code, 'OK')
  assert.ok(list.data.items.every(item => item.roomId !== roomId))
  const response = await removed.request.get('/api/v1' + room + '/replay')
  assert.equal(response.status(), 403)
  await teacher(room + '/end', { expectedVersion: 2 })
  console.log('PASS 离开后从首页打开回放，被移出者访问返回 403', roomId)
} finally {
  await browser.close()
}
