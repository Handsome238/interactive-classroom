import type { components } from '../../shared/api/generated'
import type { RoomEvent } from '../../shared/realtime/protocol'
import { applyRoundEvent, type Answer, type Round } from '../student/state/round-state'

type Room = components['schemas']['Room']
type Snapshot = components['schemas']['Snapshot']
type TextMessage = components['schemas']['TextMessage']

/**
 * 回放状态：从快照起步，按 `roomSeq` 顺序应用事件。
 *
 * 只依赖持久化事件，不读任何「当前行」，因此结课后的清理不会改写历史。
 * 与后端 `RoomStateApplier` 一一对应；选项顺序沿用开题时的个人顺序。
 */
export type ReplayState = {
  room: Room | null
  /** 按开题先后排列的轮次。 */
  rounds: Round[]
  /** 游标处仍然生效的轮次。 */
  activeRound: Round | null
  /** 本人在游标处的作答。 */
  myAnswer: Answer | null
  messages: TextMessage[]
}

export function emptyReplayState(): ReplayState {
  return { room: null, rounds: [], activeRound: null, myAnswer: null, messages: [] }
}

export function replayFromSnapshot(snapshot: Snapshot): ReplayState {
  const active = snapshot.activeRound ?? null
  return {
    room: snapshot.room,
    rounds: active ? [active] : [],
    activeRound: active,
    myAnswer: snapshot.myAnswer ?? null,
    messages: [...(snapshot.recentMessages ?? [])],
  }
}

export function applyReplayEvents(state: ReplayState, events: RoomEvent[], viewerId: string): ReplayState {
  if (events.length === 0) return state
  const rounds = new Map(state.rounds.map(round => [round.roundId, round]))
  let room = state.room
  let activeRoundId = state.activeRound?.roundId ?? null
  let myAnswer = state.myAnswer
  let messages = state.messages

  for (const event of events) {
    const payload = event.payload as Record<string, unknown>
    switch (event.type) {
      case 'ROOM_UPDATED':
      case 'ROOM_STARTED':
      case 'ROOM_ENDED':
        room = (payload.room as Room | undefined) ?? room
        break
      case 'ROUND_CREATED':
      case 'ROUND_OPENED': {
        const next = applyRoundEvent(null, event)
        if (!next) break
        rounds.set(next.roundId, next)
        if (event.type === 'ROUND_OPENED') activeRoundId = next.roundId
        break
      }
      case 'ROUND_CLOSED':
      case 'ROUND_REVEALED': {
        const roundId = payload.roundId
        if (typeof roundId !== 'string') break
        const next = applyRoundEvent(rounds.get(roundId) ?? null, event)
        if (next) rounds.set(roundId, next)
        break
      }
      case 'ANSWER_ACCEPTED': {
        if (payload.userId !== viewerId) break
        const answer = payload.answer as Answer | undefined
        if (answer) myAnswer = answer
        break
      }
      case 'CALL_TEXT': {
        const message = payload.message as TextMessage | undefined
        if (!message) break
        if (messages.some(item => item.messageId === message.messageId)) break
        messages = [...messages.slice(-49), message]
        break
      }
      default:
        break
    }
  }

  return {
    room,
    rounds: [...rounds.values()],
    activeRound: activeRoundId ? rounds.get(activeRoundId) ?? null : null,
    myAnswer,
    messages,
  }
}
