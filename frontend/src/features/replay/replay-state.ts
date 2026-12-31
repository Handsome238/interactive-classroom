import type { components } from '../../shared/api/generated'
import type { RoomEvent } from '../../shared/realtime/protocol'
import { applyRoundEvent, type Answer, type Round } from '../student/state/round-state'

type TeacherStats = Pick<components['schemas']['Statistics'],
  'roundId' | 'throughSeq' | 'submittedCount' | 'correctCount' | 'optionCounts'>

function teacherTotals(round: Round, throughSeq: string, source?: TeacherStats | null): TeacherStats {
  return {
    roundId: round.roundId, throughSeq,
    submittedCount: source?.submittedCount ?? 0,
    correctCount: source?.correctCount ?? 0,
    optionCounts: source?.optionCounts ?? round.options.map(o => ({optionId:o.optionId, count:0})),
  }
}

type Room = components['schemas']['Room']
type Snapshot = components['schemas']['Snapshot']
type TextMessage = components['schemas']['TextMessage']
export type Hand = components['schemas']['Hand']
export type Call = components['schemas']['Call']

const ACTIVE_CALL_STATES = ['INVITED', 'CONNECTING', 'ACTIVE']

/**
 * 回放状态：从快照起步，按 `roomSeq` 顺序应用事件。
 *
 * 只依赖持久化事件，不读任何「当前行」，因此结课后的清理不会改写历史
 * （计划书 7.3：回放以事件驱动同样的题目、队列和作答展示）。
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
  teacherStats?: TeacherStats
  /** 举手队列，含已取消与已选中项。 */
  hands: Hand[]
  /** 游标处仍在进行的互动。 */
  activeCall: Call | null
  messages: TextMessage[]
}

export function emptyReplayState(): ReplayState {
  return { room: null, rounds: [], activeRound: null, myAnswer: null, hands: [], activeCall: null, messages: [] }
}

export function replayFromSnapshot(snapshot: Snapshot): ReplayState {
  const active = snapshot.activeRound ?? null
  return {
    room: snapshot.room,
    rounds: active ? [active] : [],
    activeRound: active,
    teacherStats: active && snapshot.statistics
      ? teacherTotals(active, snapshot.throughSeq, snapshot.statistics)
      : undefined,
    myAnswer: snapshot.myAnswer ?? null,
    hands: [...(snapshot.hands ?? [])],
    activeCall: snapshot.activeCall ?? null,
    messages: [...(snapshot.recentMessages ?? [])],
  }
}

/** 等待中的队列，按 `queueSeq` 稳定排序（计划书 6：十进制字符串用 BigInt 比较）。 */
export function waitingQueue(state: ReplayState): Hand[] {
  return state.hands
    .filter(hand => hand.state === 'WAITING')
    .sort((left, right) => {
      const a = BigInt(left.queueSeq)
      const b = BigInt(right.queueSeq)
      return a < b ? -1 : a > b ? 1 : 0
    })
}

export function applyReplayEvents(state: ReplayState, events: RoomEvent[], viewerId: string): ReplayState {
  if (events.length === 0) return state
  const rounds = new Map(state.rounds.map(round => [round.roundId, round]))
  const hands = new Map(state.hands.map(hand => [hand.handId, hand]))
  let room = state.room
  let activeRoundId = state.activeRound?.roundId ?? null
  let myAnswer = state.myAnswer
  let teacherStats = state.teacherStats
  let activeCall = state.activeCall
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
        if (event.type === 'ROUND_OPENED') {
          if (next.roundId !== activeRoundId) myAnswer = null
          activeRoundId = next.roundId
          if (room?.ownerId === viewerId) teacherStats = teacherTotals(next, event.roomSeq)
        }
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
        const answer = payload.answer as Answer | undefined
        // 教师统计只累计当前轮次、快照之后的新回执。保留旧帧供定位和对照。
        if (answer && room?.ownerId === viewerId && teacherStats && answer.roundId === teacherStats.roundId &&
            BigInt(event.roomSeq) > BigInt(teacherStats.throughSeq)) {
          teacherStats = {
            roundId: answer.roundId, throughSeq: event.roomSeq,
            submittedCount: teacherStats.submittedCount + 1,
            correctCount: teacherStats.correctCount + Number(answer.isCorrect === true),
            optionCounts: teacherStats.optionCounts.map(o => answer.selectedOptionIds.includes(o.optionId)
              ? {...o, count:o.count + 1} : o),
          }
        }
        if (answer && answer.roundId === activeRoundId && payload.userId === viewerId) myAnswer = answer
        break
      }
      case 'HAND_RAISED': {
        const hand = payload.hand as Hand | undefined
        if (hand) hands.set(hand.handId, hand)
        break
      }
      case 'HAND_CANCELLED': {
        const handId = payload.handId
        if (typeof handId !== 'string') break
        const current = hands.get(handId)
        if (current) hands.set(handId, { ...current, state: 'CANCELLED' })
        break
      }
      case 'CALL_CHANGED': {
        const call = payload.call as Call | undefined
        if (!call) break
        activeCall = ACTIVE_CALL_STATES.includes(call.state) ? call : null
        // 被邀请的举手同时离开等待队列；D 可能不再单独发送 HAND_CANCELLED。
        if (call.handId && ACTIVE_CALL_STATES.includes(call.state)) {
          const hand = hands.get(call.handId)
          if (hand) hands.set(call.handId, { ...hand, state: 'SELECTED' })
        }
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
    teacherStats,
    hands: [...hands.values()],
    activeCall,
    messages,
  }
}
