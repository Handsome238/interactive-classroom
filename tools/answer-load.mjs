import { randomUUID } from 'node:crypto'
import { mkdirSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { trackTeacherPaints } from './teacher-paints.mjs'

async function write(session, path, body, method = 'POST') {
  const response = await session.call(method, '/api/v1' + path, {
    body, headers: { 'Idempotency-Key': randomUUID() }
  })
  if (response.json?.code !== 'OK' || response.status >= 300) {
    throw new Error(path + ' HTTP ' + response.status + ' ' + response.json?.code)
  }
  return response.json.data
}

// 批次内所有请求同时发起，记录每份回执首次被教师页面覆盖的时刻。
async function measure(sessions, path, body, roomId, lookup, timeoutMs) {
  const samples = await Promise.all(sessions.map(async ({ session, record }) => {
    const sample = { username: record.username, startedAt: performance.now() }
    try {
      const response = await session.call('POST', '/api/v1' + path, {
        body, headers: { 'Idempotency-Key': randomUUID() }
      })
      sample.status = response.status
      sample.requestId = response.json?.requestId
      if (![200, 201].includes(response.status) || response.json?.code !== 'OK') {
        sample.error = response.json?.code ?? 'HTTP ' + response.status
      } else {
        const { answerId, roundId, roomSeq, handId, queueSeq } = response.json.data
        sample.receipt = { answerId, roundId, roomSeq, handId, queueSeq }
        if (response.status === 200) sample.error = '重复请求，单列回执'
      }
    } catch (error) {
      sample.error = error.message
    }
    return sample
  }))
  const pending = new Set(samples.filter(s => s.receipt && !s.error))
  const until = performance.now() + timeoutMs
  while (pending.size && performance.now() < until) {
    for (const sample of pending) {
      const frame = lookup(roomId, sample.receipt, sample.startedAt)
      if (!frame) continue
      sample.paint = frame
      pending.delete(sample)
    }
    if (pending.size) await sleep(20)
  }
  for (const sample of pending) sample.error = '未收到教师绘制确认'
  return samples
}

export async function runAnswerLoad({ root, config, teacher, sockets, room, metric }) {
  const { chromium } = createRequire(import.meta.url)('playwright')
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH || undefined })
  const roomId = room.roomId
  const path = '/rooms/' + roomId
  const answers = [], hands = [], batches = []
  const target = resolve(root, 'artifacts', 'load')
  const file = resolve(target, new Date().toISOString().replace(/[:.]/g, '-') + '-answers.json')
  const report = { roomId, students: config.students, rounds: config.rounds, batches, answers, hands }
  try {
    const post = (suffix, body) => write(teacher, suffix, body)
    const { knowledgePointId } = await post('/knowledge-points', { name: '计时-' + randomUUID().slice(0, 8) })
    const question = await post('/questions', {
      type: 'SINGLE', knowledgePointId, stem: '哪个数字更大？',
      options: [{ optionId: 'a', text: '2' }, { optionId: 'b', text: '1' }],
      correctOptionIds: ['a'], explanation: '2 大于 1'
    })
    const started = await post(path + '/start', { expectedVersion: room.version })
    const context = await browser.newContext({ ignoreHTTPSErrors: true, baseURL: config.base })
    await context.addCookies([...teacher.cookies].map(([name, value]) => ({ name, value, url: config.base })))
    const page = await context.newPage()
    page.setDefaultTimeout(config.timeoutMs)
    const lookup = await trackTeacherPaints(page)
    await page.goto('/teacher' + path)
    await page.locator('[data-state="RUNNING"]').first().waitFor()
    await page.locator('.interaction-panel[data-connection="online"]').waitFor()
    for (let i = 0; i < config.rounds; i++) {
      if (sockets.some(s => s.socket.readyState !== 1)) throw new Error('有学生已断线')
      const draft = await post(path + '/rounds', {
        questionId: question.questionId, questionVersion: question.version,
        durationSeconds: 300, shuffleOptions: false, sourceRoundId: null
      })
      const url = path + '/rounds/' + draft.roundId
      const opened = await post(url + '/open', { expectedVersion: draft.version })
      if (opened.eligibleCount !== sockets.length) throw new Error('冻结名单人数不符')
      const stats = page.locator(`[data-stat-round="${draft.roundId}"]`)
      await stats.waitFor()
      const group = await measure(sockets, url + '/answers', { selectedOptionIds: ['a'] }, roomId, lookup, config.timeoutMs)
      answers.push(...group)
      const spreadMs = group.at(-1).startedAt - group[0].startedAt
      batches.push({ roundId: draft.roundId, spreadMs })
      if (spreadMs > 1000 || group.some(s => s.error || s.receipt.roundId !== draft.roundId)) {
        throw new Error('作答发起超过一秒或回执、绘制确认不完整')
      }
      await page.locator(`[data-stat-round="${draft.roundId}"][data-submitted="${sockets.length}"]`).waitFor()
      const student = sockets[i % sockets.length]
      const [hand] = await measure([student], path + '/hands', undefined, roomId, lookup, config.timeoutMs)
      hands.push(hand)
      if (hand.error) throw new Error('举手失败 ' + hand.error)
      await write(student.session, path + '/hands/me', undefined, 'DELETE')
      await post(url + '/close', { expectedVersion: opened.version })
      console.log(`第 ${i + 1} 轮：${group.length} 份答案，发起跨度 ${spreadMs.toFixed(1)} ms，举手绘制 ${hand.paint.durationMs.toFixed(1)} ms`)
      if (i + 1 < config.rounds) await sleep(Math.max(0, 1000 - (performance.now() - hand.startedAt)))
    }
    await post(path + '/end', { expectedVersion: started.version })
    if (new Set(answers.map(s => s.receipt.answerId)).size !== config.students * config.rounds) {
      throw new Error('成功答案 ID 数量不符')
    }
    if (sockets.some(s => s.socket.readyState !== 1)) throw new Error('有学生已断线')
  } catch (error) {
    report.error = error.message
    throw error
  } finally {
    const summarize = samples => ({
      ...metric(samples.map(s => s.paint?.durationMs)),
      replays: samples.filter(s => s.status === 200).length,
      errors: samples.filter(s => s.error).length,
      errorRate: samples.length ? samples.filter(s => s.error).length / samples.length : null
    })
    report.answerTiming = summarize(answers)
    report.handTiming = summarize(hands)
    report.receipts = answers.filter(s => s.receipt).map(s => s.receipt)
    mkdirSync(target, { recursive: true })
    writeFileSync(file, JSON.stringify(report, null, 2))
    console.log('作答与举手计时（毫秒）', report.answerTiming, report.handTiming)
    console.log('回执与原始记录', file)
    await browser.close()
  }
}
