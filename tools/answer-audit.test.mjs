import test from 'node:test'
import assert from 'node:assert/strict'
import { listAnswers, compareAnswers } from './answer-audit.mjs'

const row = (id, roundId = 'r') => ({ answerId: 'a' + id, roundId, roomSeq: String(id) })
const page = (items, nextCursor = null) => ({ status: 200, json: { data: { items, nextCursor } } })

test('遍历 21 轮，末轮有 101 份答案，游标按原值传回', async () => {
  const session = { async get(path) {
    const url = new URL(path, 'https://localhost')
    const cursor = url.searchParams.get('cursor')
    if (url.pathname.endsWith('/rounds')) {
      if (cursor === 'next+/=') return page([{ roundId: 'last' }])
      return page(Array.from({ length: 20 }, (_, i) => ({ roundId: 'r' + i })), 'next+/=')
    }
    if (!url.pathname.endsWith('/last/answers')) return page([])
    if (cursor === 'last-page') return page([{ answer: row(101, 'last') }])
    return page(Array.from({ length: 100 }, (_, i) => ({ answer: row(i + 1, 'last') })), 'last-page')
  } }
  const { rounds, answers } = await listAnswers(session, 'room')
  assert.equal(rounds, 21)
  assert.equal(answers.length, 101)
  assert.deepEqual(answers.at(-1), row(101, 'last'))
})

test('轮次或明细缺页、游标不推进时终止核对', async () => {
  const bad = { status: 503 }
  await assert.rejects(listAnswers({ get: async () => bad }, 'room'), /503/)
  const pages = [page([{ roundId: 'r' }]), page([], 'next'), bad]
  await assert.rejects(listAnswers({ get: async () => pages.shift() }, 'room'), /第 2 页.*503/)
  await assert.rejects(listAnswers({ get: async () => page([], 'again') }, 'room'), /游标/)
})

test('识别等量错号、重复事件、轮次或课堂序号错位，允许同一回执重放', () => {
  const diff = compareAnswers([row(1), row(2)], [row(1), row(3)])
  assert.equal(diff.ok, false)
  assert.deepEqual(diff.missing, ['a2'])
  assert.deepEqual(diff.extra, ['a3'])
  assert.equal(compareAnswers([row(1)], [row(1), row(1)]).ok, false)
  assert.equal(compareAnswers([row(1)], [row(1, 'other')]).ok, false)
  assert.equal(compareAnswers([row(1)], [{ ...row(1), roomSeq: '2' }]).ok, false)
  assert.equal(compareAnswers([row(1), row(1)], [row(1)], true).ok, true)
  assert.equal(compareAnswers([row(1), row(1, 'other')], [row(1)], true).ok, false)
})
