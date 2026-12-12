import type { components } from '../../../shared/api/generated'
import type { RoomEvent } from '../../../shared/realtime/protocol'

export type Round = components['schemas']['Round']
export type Answer = components['schemas']['Answer']
type Snapshot = components['schemas']['Snapshot']

type Payload = Record<string, unknown>

export type RoundState = {
  /** 当前轮次；未开题时为 null。 */
  round: Round | null
  /** 本人的作答回执；未提交为 null。 */
  myAnswer: Answer | null
}

export const emptyRoundState: RoundState = { round: null, myAnswer: null }

export function snapshotToRoundState(snapshot: Snapshot): RoundState {
  return { round: snapshot.activeRound ?? null, myAnswer: snapshot.myAnswer ?? null }
}

function version(payload: Payload, fallback: number): number {
  const value = payload.version
  return typeof value === 'number' && Number.isInteger(value) ? value : fallback
}

/**
 * 客户端的事件→状态函数，语义与后端的 `RoomStateApplier` 保持一致。
 *
 * 两个关键点：
 * 1. `ROUND_CLOSED` / `ROUND_REVEALED` 的载荷只有 `roundId`、`version`、`solution`，
 *    没有完整轮次。因此这里做部分合并，**保留开题时按本人排列的选项顺序**——
 *    若整体替换成事件里的选项，学生会看到顺序跳变。
 * 2. `ROUND_OPENED` 携带完整轮次；换到新轮次时清空本人旧作答。
 */
export function reduceRound(state: RoundState, events: RoomEvent[], viewerId: string): RoundState {
  let round = state.round
  let myAnswer = state.myAnswer

  for (const event of events) {
    const payload = event.payload as Payload
    switch (event.type) {
      case 'ROUND_OPENED': {
        const next = payload.round as Round | undefined
        if (!next) break
        if (next.roundId !== round?.roundId) myAnswer = null
        round = next
        break
      }
      case 'ROUND_CLOSED': {
        if (!round || payload.roundId !== round.roundId) break
        round = { ...round, state: 'CLOSED', version: version(payload, round.version) }
        break
      }
      case 'ROUND_REVEALED': {
        if (!round || payload.roundId !== round.roundId) break
        round = {
          ...round,
          state: 'REVEALED',
          version: version(payload, round.version),
          solution: (payload.solution as Round['solution']) ?? round.solution,
        }
        break
      }
      case 'ANSWER_ACCEPTED': {
        if (payload.userId !== viewerId) break
        const answer = payload.answer as Answer | undefined
        if (answer) myAnswer = answer
        break
      }
      default:
        break
    }
  }

  if (round === state.round && myAnswer === state.myAnswer) return state
  return { round, myAnswer }
}

/** 本轮是否还能选择与提交：只有 OPEN 且尚未到截止时间。 */
export function canAnswer(round: Round | null, remaining: number | null): boolean {
  return round?.state === 'OPEN' && round.eligible && (remaining === null || remaining > 0)
}
