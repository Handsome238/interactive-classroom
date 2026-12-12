import { describe, expect, it } from 'vitest'
import { canAnswer, emptyRoundState, reduceRound, snapshotToRoundState, type Round } from './round-state'
import type { RoomEvent } from '../../../shared/realtime/protocol'

function round(id: string, options = ['opt_a', 'opt_b']): Round {
  return {
    roundId: id,
    roomId: 'room',
    questionId: 'question',
    questionVersion: 1,
    state: 'OPEN',
    version: 1,
    type: 'SINGLE',
    stem: '题干',
    options: options.map(optionId => ({ optionId, text: optionId })),
    knowledgePointId: 'knowledge',
    durationSeconds: 60,
    openedAt: '2026-12-12T00:00:00.000Z',
    deadlineAt: '2026-12-12T00:01:00.000Z',
    eligibleCount: 2,
    eligible: true,
    solution: null,
    sourceRoundId: null,
  } as unknown as Round
}

function event(type: RoomEvent['type'], payload: object): RoomEvent {
  return {
    eventId: 'event', roomId: 'room', roomSeq: '1', type,
    occurredAt: '2026-12-12T00:00:00.000Z', schemaVersion: 1, payload,
  } as unknown as RoomEvent
}

const answer = { answerId: 'a1', roundId: 'r1', selectedOptionIds: ['opt_a'], acceptedAt: '2026-12-12T00:00:10.000Z', roomSeq: '9', isCorrect: null }

describe('round state', () => {
  it('安装快照时取得当前轮次与本人作答', () => {
    const state = snapshotToRoundState({ activeRound: round('r1'), myAnswer: null } as never)
    expect(state.round?.roundId).toBe('r1')
    expect(state.myAnswer).toBeNull()
  })

  it('收到新轮次开题时替换轮次并清空上一轮作答', () => {
    const before = { round: round('r1'), myAnswer: answer as never }
    const after = reduceRound(before, [event('ROUND_OPENED', { round: round('r2') })], 'student')
    expect(after.round?.roundId).toBe('r2')
    expect(after.myAnswer).toBeNull()
  })

  it('截止只合并状态与版本，保留按本人排列的选项顺序', () => {
    const before = { round: round('r1', ['opt_b', 'opt_a']), myAnswer: null }
    const after = reduceRound(before, [event('ROUND_CLOSED', { roundId: 'r1', version: 2, closedAt: '2026-12-12T00:01:00.000Z' })], 'student')
    expect(after.round?.state).toBe('CLOSED')
    expect(after.round?.version).toBe(2)
    expect(after.round?.options.map(option => option.optionId)).toEqual(['opt_b', 'opt_a'])
  })

  it('公布带上标准答案，仍在同一轮次上合并', () => {
    const before = { round: round('r1'), myAnswer: null }
    const solution = { correctOptionIds: ['opt_a'], explanation: '因为唯一约束' }
    const after = reduceRound(before, [event('ROUND_REVEALED', { roundId: 'r1', version: 3, solution })], 'student')
    expect(after.round?.state).toBe('REVEALED')
    expect(after.round?.solution).toEqual(solution)
  })

  it('只记录本人被接受的作答，别人的事件不改本地状态', () => {
    const before = { round: round('r1'), myAnswer: null }
    const other = reduceRound(before, [event('ANSWER_ACCEPTED', { userId: 'classmate', answer })], 'student')
    expect(other).toBe(before)

    const mine = reduceRound(before, [event('ANSWER_ACCEPTED', { userId: 'student', answer })], 'student')
    expect(mine.myAnswer).toEqual(answer)
  })

  it('无关事件与过期轮次的截止事件都不改变引用，避免无谓重渲染', () => {
    const before = { round: round('r1'), myAnswer: null }
    expect(reduceRound(before, [event('CALL_TEXT', { message: {} })], 'student')).toBe(before)
    expect(reduceRound(before, [event('ROUND_CLOSED', { roundId: 'r9', version: 2 })], 'student')).toBe(before)
  })

  it('只有开题状态且未到截止、且本人在名单内才允许作答', () => {
    expect(canAnswer(round('r1'), 1000)).toBe(true)
    expect(canAnswer(round('r1'), 0)).toBe(false)
    expect(canAnswer(round('r1'), null)).toBe(true)
    expect(canAnswer({ ...round('r1'), state: 'CLOSED' }, 1000)).toBe(false)
    expect(canAnswer({ ...round('r1'), eligible: false }, 1000)).toBe(false)
    expect(canAnswer(null, 1000)).toBe(false)
    expect(emptyRoundState.round).toBeNull()
  })
})
