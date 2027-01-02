import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import { compareAnswers } from './answer-audit.mjs'
import { firstPaint } from './teacher-paints.mjs'

export function timings(samples, kind, roomId) {
  const values = samples.map(({ status, error, paint, receipt, startedAt }) => {
    assert(status === 201 && !error && paint?.kind === kind, '存在失败、重试或缺失绘制的请求')
    const hit = firstPaint([paint], roomId, receipt, startedAt)
    assert(hit && Number.isFinite(startedAt) && Number.isFinite(paint.receivedAt) && Number.isFinite(hit.durationMs) && hit.durationMs === paint.durationMs, '绘制与回执或计时不符')
    return hit.durationMs
  }).sort((a, b) => a - b)
  assert(values.length > 0, '无绘制记录')
  const quantile = q => values[Math.ceil(values.length * q) - 1]
  return { count: values.length, p50: quantile(.5), p95: quantile(.95), p99: quantile(.99),
    max: values.at(-1), errors: 0, replays: 0, errorRate: 0 }
}

export function checkReport(load, sessions, reconciliation) {
  const { roomId, batches, answers, hands, receipts } = load
  assert(roomId && roomId === sessions.roomId && roomId === reconciliation.roomId, '三份记录必须属于同一课堂')
  assert(!load.error && [load, sessions].every(s => s.students === 200 && s.rounds === 100), '只接受完整的 200 人 × 100 轮记录')
  const names = new Set(sessions.records.map(r => r.username))
  assert(names.size === 200 && sessions.records.length === 200 && sessions.records.every(r =>
    r.username && r.subscribed === true && Number.isInteger(r.pongs) && r.pongs > 0
    && r.closedCode === null && r.disconnectedAt === null && !r.error), '存在掉线、重复、缺少订阅或心跳的会话')
  assert(batches.length === 100 && new Set(batches.map(b => b.roundId)).size === 100, '轮次不足或重复')
  assert(answers.length === 20000 && hands.length === 100, '答题或举手数量不足')
  assert(hands.every(h => names.has(h.username) && h.receipt?.handId && h.receipt.queueSeq)
    && new Set(hands.map(h => h.receipt.handId)).size === 100, '举手回执重复或无效')
  const groups = new Map(batches.map(b => [b.roundId, []]))
  for (const a of answers) {
    assert(names.has(a.username) && groups.has(a.receipt?.roundId), '答案来自未知轮次或账号')
    groups.get(a.receipt.roundId).push(a)
  }
  for (const { roundId, spreadMs } of batches) {
    const group = groups.get(roundId)
    assert(new Set(group.map(a => a.username)).size === 200, '同一轮必须覆盖全部 200 名学生')
    const starts = group.map(a => a.startedAt)
    assert(Math.max(...starts) - Math.min(...starts) === spreadMs && spreadMs <= 1000, '发起跨度不符或超过 1 秒')
  }
  assert(compareAnswers(answers.map(a => a.receipt), receipts).ok, '原始答案与回执清单不一致')
  const { checks, audit, headSeq, eventCount } = reconciliation
  assert(Number.isSafeInteger(headSeq) && headSeq >= answers.length && headSeq === eventCount
    && audit.rounds === 100 && checks.every(c => c.status === 'PASS'), '对账有缺项或未通过')
  for (const id of ['C1','C2','C3','C4','C5','C6','C7a','C7b','C7']) {
    assert(checks.some(c => c.id === id), '缺少对账项 ' + id)
    if (id.startsWith('C7')) {
      const diff = audit[id]
      assert(diff.ok && diff.expected === 20000 && diff.actual === 20000 && !diff.duplicates.length, '明细核对不完整 ' + id)
    }
  }
  const answer = timings(answers, 'ANSWER_RENDER', roomId)
  const hand = timings(hands, 'HAND_RENDER', roomId)
  return { roomId, students: names.size, rounds: groups.size, disconnects: 0,
    pongs: sessions.records.reduce((total, r) => total + r.pongs, 0),
    maxSpreadMs: Math.max(...batches.map(b => b.spreadMs)), answer, hand, headSeq, eventCount,
    checks, passed: answer.p99 < 1000 && hand.p99 < 300 }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const paths = process.argv.slice(2)
  assert(paths.length === 3, '用法 node tools/check-load-report.mjs 作答.json 会话.json 对账.json')
  const result = checkReport(...paths.map(path => JSON.parse(readFileSync(path, 'utf8'))))
  console.log(JSON.stringify(result, null, 2))
  if (!result.passed) process.exitCode = 1
}
