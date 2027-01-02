import { test } from 'node:test'
import assert from 'node:assert/strict'
import { checkReport, timings } from './check-load-report.mjs'

const hand = durationMs => ({
  status: 201, startedAt: 10, receipt: { handId: 'h', queueSeq: '4' },
  paint: { roomId: 'r', kind: 'HAND_RENDER', handId: 'h', queueSeq: '4', receivedAt: 10 + durationMs, durationMs }
})

test('P99 取升序第 99 个样本，不用平均值掩盖长尾', () => {
  const samples = Array.from({ length: 100 }, (_, i) => hand(201 + i))
  const result = timings(samples.reverse(), 'HAND_RENDER', 'r')
  assert.equal(result.p99, 299)
  assert.equal(result.max, 300)
})

test('缺绘制、跨课堂、错序、重试和被篡改的计时不能被丢弃', () => {
  const sample = hand(50)
  for (const change of [{ paint: null }, { status: 200 }, { startedAt: 11 },
    { paint: { ...sample.paint, roomId: 'other' } }, { paint: { ...sample.paint, queueSeq: '5' } }]) {
    assert.throws(() => timings([sample, { ...sample, ...change }], 'HAND_RENDER', 'r'))
  }
})

test('拒绝混用两间课堂的记录、缺少心跳和掉线的会话', () => {
  const meta = { roomId: 'r', students: 200, rounds: 100 }
  assert.throws(() => checkReport(meta, meta, { roomId: 's' }), /同一课堂/)
  for (const change of [{ closedCode: 1013 }, { pongs: 0 }, { subscribed: false }]) {
    const records = Array.from({ length: 200 }, (_, i) => ({
      username: 's' + i, subscribed: true, closedCode: null, disconnectedAt: null, pongs: 1
    }))
    Object.assign(records[199], change)
    assert.throws(() => checkReport(meta, { ...meta, records }, meta), /会话/)
  }
})
