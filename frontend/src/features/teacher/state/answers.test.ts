import { nextTick, shallowRef } from 'vue'
import { expect, it } from 'vitest'
import type { Snapshot } from '../api/requests'
import { useAnswerProgress } from './answers'

function snapshot(roundId:string, throughSeq:string) {
  return {activeRound:{roundId},throughSeq} as Snapshot
}
function receipt(roomSeq:string) {
  return {roomSeq,eventId:'event-'+roomSeq,occurredAt:'2026-12-29T08:00:00Z'}
}

it('新题作答先于开题快照时，旧题仍按原序号显示，切题后补读新题', async () => {
  const current = shallowRef(snapshot('乙','4'))
  const {answerSeq,record,takeSample} = useAnswerProgress(current)
  record('乙',receipt('5'))
  record('甲',receipt('8'))
  current.value = snapshot('乙','6')
  await nextTick()
  expect(answerSeq.value).toBe('5')
  current.value = snapshot('甲','7')
  await nextTick()
  expect(answerSeq.value).toBe('8')
  expect(takeSample('乙','8')).toBeUndefined()
  expect(takeSample('甲','7')).toBeUndefined()
  expect(takeSample('甲','8')?.eventId).toBe('event-8')
  expect(takeSample('甲','9')).toBeUndefined()
  expect(answerSeq.value).toBe('8')
})

it('快照初次加载期间的连续作答取最大长序号，重复事件不重复抽样', async () => {
  const current = shallowRef<Snapshot|null>(null)
  const {answerSeq,record,takeSample} = useAnswerProgress(current)
  const seq = '9007199254740993'
  record('甲',receipt('9007199254740992'))
  record('甲',receipt(seq))
  record('甲',receipt('9007199254740992'))
  expect(answerSeq.value).toBe('0')
  current.value = snapshot('甲','9007199254740991')
  await nextTick()
  expect(answerSeq.value).toBe(seq)
  expect(takeSample('甲',seq)?.roomSeq).toBe(seq)
  record('甲',receipt(seq))
  expect(takeSample('甲',seq)).toBeUndefined()
  current.value = snapshot('乙','9007199254740994')
  await nextTick()
  expect(answerSeq.value).toBe('0')
})
