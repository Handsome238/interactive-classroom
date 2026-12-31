import { describe, expect, it } from 'vitest'
import { applyReplayEvents, emptyReplayState, replayFromSnapshot, waitingQueue } from './replay-state'
import type { RoomEvent } from '../../shared/realtime/protocol'
import type { Round } from '../student/state/round-state'

function round(id: string, options = ['opt_a', 'opt_b']): Round {
  return {
    roundId: id, roomId: 'room', questionId: 'question', questionVersion: 1,
    state: 'OPEN', version: 1, type: 'SINGLE', stem: `题干 ${id}`,
    options: options.map(optionId => ({ optionId, text: optionId })),
    knowledgePointId: 'knowledge', durationSeconds: 60,
    openedAt: '2026-12-12T00:00:00.000Z', deadlineAt: '2026-12-12T00:01:00.000Z',
    eligibleCount: 2, eligible: true, solution: null, sourceRoundId: null,
  } as unknown as Round
}

function event(type: RoomEvent['type'], payload: object, seq = '1'): RoomEvent {
  return {
    eventId: `e${seq}`, roomId: 'room', roomSeq: seq, type,
    occurredAt: '2026-12-12T00:00:00.000Z', schemaVersion: 1, payload,
  } as unknown as RoomEvent
}

const answer = {
  answerId: 'a1', roundId: 'r1', selectedOptionIds: ['opt_a'],
  acceptedAt: '2026-12-12T00:00:10.000Z', roomSeq: '9', isCorrect: null,
}

describe('replay state', () => {
  it('从快照起步，保留快照里的轮次与本人作答', () => {
    const state = replayFromSnapshot({
      room: { title: '课堂' }, activeRound: round('r1'), myAnswer: answer, recentMessages: [],
    } as never)
    expect(state.room?.title).toBe('课堂')
    expect(state.rounds).toHaveLength(1)
    expect(state.activeRound?.roundId).toBe('r1')
    expect(state.myAnswer).toEqual(answer)
  })

  it('按开题顺序累积轮次，并把活动轮次推进到最新一次开题', () => {
    const start = emptyReplayState()
    const first = applyReplayEvents(start, [event('ROUND_OPENED', { round: round('r1') }, '2')], 'student')
    const second = applyReplayEvents(first, [event('ROUND_OPENED', { round: round('r2') }, '6')], 'student')
    expect(second.rounds.map(item => item.roundId)).toEqual(['r1', 'r2'])
    expect(second.activeRound?.roundId).toBe('r2')
  })

  it('截止与公布都只做部分合并，选项顺序保持开题时的个人顺序', () => {
    let state = applyReplayEvents(emptyReplayState(), [event('ROUND_OPENED', { round: round('r1', ['opt_b', 'opt_a']) })], 'student')
    state = applyReplayEvents(state, [event('ROUND_CLOSED', { roundId: 'r1', version: 2 })], 'student')
    expect(state.activeRound?.state).toBe('CLOSED')
    expect(state.activeRound?.options.map(option => option.optionId)).toEqual(['opt_b', 'opt_a'])

    state = applyReplayEvents(state, [event('ROUND_REVEALED', { roundId: 'r1', version: 3, solution: { correctOptionIds: ['opt_a'], explanation: '解释' } })], 'student')
    expect(state.activeRound?.state).toBe('REVEALED')
    expect(state.activeRound?.solution?.correctOptionIds).toEqual(['opt_a'])
  })

  it('只记录本人的作答，别人的作答不进个人视图', () => {
    const start = applyReplayEvents(emptyReplayState(), [event('ROUND_OPENED', { round: round('r1') })], 'student')
    const other = applyReplayEvents(start, [event('ANSWER_ACCEPTED', { userId: 'classmate', answer }, '5')], 'student')
    expect(other.myAnswer).toBeNull()

    const mine = applyReplayEvents(start, [event('ANSWER_ACCEPTED', { userId: 'student', answer }, '5')], 'student')
    expect(mine.myAnswer).toEqual(answer)
    const next = applyReplayEvents(mine, [
      event('ROUND_OPENED', { round: round('r2') }, '6'),
      event('ANSWER_ACCEPTED', { userId: 'student', answer }, '5'),
    ], 'student')
    expect(next.myAnswer).toBeNull()
  })

  it('课堂标题变化与文字消息按序重建，重复消息不叠加', () => {
    let state = applyReplayEvents(emptyReplayState(), [event('ROOM_UPDATED', { room: { title: '改名后' } })], 'student')
    expect(state.room?.title).toBe('改名后')

    const message = { messageId: 'm1', callId: 'c1', senderId: 'teacher', text: '你好', roomSeq: '7' }
    state = applyReplayEvents(state, [event('CALL_TEXT', { message }, '7')], 'student')
    state = applyReplayEvents(state, [event('CALL_TEXT', { message }, '7')], 'student')
    expect(state.messages).toHaveLength(1)
  })

  it('举手队列按 queueSeq 用 BigInt 排序，取消后离开队列', () => {
    const hand = (handId: string, queueSeq: string) => ({
      handId, userId: `user-${handId}`, displayName: handId, state: 'WAITING',
      raisedAt: '2026-12-12T00:00:00.000Z', queueSeq,
    })
    let state = applyReplayEvents(emptyReplayState(), [event('HAND_RAISED', { hand: hand('h2', '12') }, '12')], 'student')
    state = applyReplayEvents(state, [event('HAND_RAISED', { hand: hand('h1', '9') }, '9')], 'student')
    // 字符串排序会把 '12' 排在 '9' 前面，必须按 BigInt 比较。
    expect(waitingQueue(state).map(item => item.handId)).toEqual(['h1', 'h2'])

    state = applyReplayEvents(state, [event('HAND_CANCELLED', { handId: 'h1' }, '13')], 'student')
    expect(waitingQueue(state).map(item => item.handId)).toEqual(['h2'])
  })

  it('被邀请的举手离开等待队列，互动结束后不再有当前通话', () => {
    const hand = { handId: 'h1', userId: 'student', displayName: '我', state: 'WAITING', raisedAt: '2026-12-12T00:00:00.000Z', queueSeq: '9' }
    let state = applyReplayEvents(emptyReplayState(), [event('HAND_RAISED', { hand }, '9')], 'student')
    state = applyReplayEvents(state, [event('CALL_CHANGED', { call: { callId: 'c1', handId: 'h1', state: 'INVITED', mediaMode: 'AUDIO' } }, '10')], 'student')
    expect(waitingQueue(state)).toHaveLength(0)
    expect(state.hands.find(item => item.handId === 'h1')?.state).toBe('SELECTED')
    expect(state.activeCall?.callId).toBe('c1')

    state = applyReplayEvents(state, [event('CALL_CHANGED', { call: { callId: 'c1', handId: 'h1', state: 'ENDED', mediaMode: 'AUDIO' } }, '20')], 'student')
    expect(state.activeCall).toBeNull()
  })
})

it('教师从历史快照继续回放时累计作答数，下一轮重新计数', () => {
  const start = replayFromSnapshot({
    room:{ownerId:'teacher'}, activeRound:round('r1'), throughSeq:'8',statistics:{submittedCount:1}
  } as never)
  const next = applyReplayEvents(start, [event('ANSWER_ACCEPTED',{userId:'student',answer},'9')], 'teacher')
  expect(next.teacherStats?.submittedCount).toBe(2)
  expect(next.myAnswer).toBeNull()
  expect(applyReplayEvents(next,[event('ROUND_OPENED',{round:round('r2')},'10')],'teacher').teacherStats?.submittedCount).toBe(0)
})

it('教师逆序开题后从头重放与快照补齐一致，重复批次和旧轮次不会重复计数', () => {
  const room = {ownerId:'t'}
  const first = round('r1')
  first.solution = {correctOptionIds:['opt_a'],explanation:'解答'}
  const opening = [
    event('ROOM_STARTED',{room},'1'),
    event('ROUND_CREATED',{round:first},'2'),
    event('ROUND_CREATED',{round:round('r2')},'3'),
    event('ROUND_OPENED',{round:round('r2')},'4'),
    event('ROUND_OPENED',{round:first},'5'),
    event('ANSWER_ACCEPTED',{answer:{...answer,isCorrect:true}},'6'),
  ]
  const head = applyReplayEvents(emptyReplayState(), opening, 't')
  const checkpoint = replayFromSnapshot({
    room, activeRound:first, throughSeq:'6', statistics:head.teacherStats,
  } as never)
  const more = [
    event('ANSWER_ACCEPTED',{answer:{...answer,selectedOptionIds:['opt_b'],isCorrect:false}},'7'),
    event('ANSWER_ACCEPTED',{answer:{...answer,roundId:'r2',isCorrect:true}},'8'),
    event('ROUND_CLOSED',{roundId:'r1',version:3},'9'),
  ]
  const full = applyReplayEvents(emptyReplayState(), [...opening,...more], 't')
  const resumed = applyReplayEvents(checkpoint, [...more,...more], 't')
  expect(resumed.teacherStats).toEqual(full.teacherStats)
  expect(head.teacherStats?.submittedCount).toBe(1)
  expect(full.teacherStats).toMatchObject({submittedCount:2,correctCount:1,
    optionCounts:[{optionId:'opt_a',count:1},{optionId:'opt_b',count:1}]})
  expect(full.activeRound?.solution).toEqual(first.solution)
  expect(applyReplayEvents(emptyReplayState(),opening,'student').teacherStats).toBeUndefined()
})
