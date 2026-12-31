import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ReplayPlayer } from './replay-player'
import type { EventPage, ReplayManifest, ReplaySnapshot, ReplaySource } from './replay-source'
import { applyReplayEvents, emptyReplayState } from './replay-state'
import type { RoomEvent } from '../../shared/realtime/protocol'
import type { Round } from '../student/state/round-state'

const TOTAL = 1500
const SNAPSHOT_INTERVAL = 200

function round(id: string): Round {
  return {
    roundId: id, roomId: 'room', questionId: 'question', questionVersion: 1,
    state: 'OPEN', version: 1, type: 'SINGLE', stem: `题干 ${id}`,
    options: [{ optionId: 'opt_a', text: 'A' }, { optionId: 'opt_b', text: 'B' }],
    knowledgePointId: 'knowledge', durationSeconds: 60,
    openedAt: '2026-01-01T00:00:00.000Z', deadlineAt: '2026-01-01T00:01:00.000Z',
    eligibleCount: 2, eligible: true, solution: null, sourceRoundId: null,
  } as unknown as Round
}

/** 序号 10、20、30… 是开题事件，其余是课堂更新；每秒一条。 */
function makeEvents(count: number): RoomEvent[] {
  const list: RoomEvent[] = []
  for (let index = 1; index <= count; index++) {
    const seq = String(index)
    const opened = index % 10 === 0
    list.push({
      eventId: `e${seq}`,
      roomId: 'room',
      roomSeq: seq,
      type: opened ? 'ROUND_OPENED' : 'ROOM_UPDATED',
      occurredAt: new Date(Date.UTC(2026, 0, 1, 0, 0, index)).toISOString(),
      schemaVersion: 1,
      payload: opened ? { round: round(`r-${seq}`) } : { room: { title: `课堂 ${seq}` } },
    } as unknown as RoomEvent)
  }
  return list
}

function snapshotAt(seq: bigint, list: RoomEvent[]): ReplaySnapshot {
  let state = emptyReplayState()
  for (const event of list) {
    if (BigInt(event.roomSeq) <= seq) state = applyReplayEvents(state, [event], 'student')
  }
  return {
    requestedSeq: seq.toString(),
    snapshotSeq: seq.toString(),
    snapshot: {
      room: state.room ?? {},
      activeRound: state.activeRound,
      myAnswer: state.myAnswer,
      statistics: null,
      hands: state.hands,
      activeCall: state.activeCall,
      recentMessages: state.messages,
      throughSeq: seq.toString(),
      generatedAt: '2026-01-01T00:00:00.000Z',
    },
  } as unknown as ReplaySnapshot
}

function sourceFor(list: RoomEvent[], options: { hideEvents?: boolean } = {}): ReplaySource {
  const head = String(list.length)
  return {
    async manifest(): Promise<ReplayManifest> {
      return {
        roomId: 'room', firstSeq: list.length > 0 ? '1' : '0', headSeq: head,
        durationMs: Math.max(0, list.length - 1) * 1000, snapshotIntervalEvents: SNAPSHOT_INTERVAL, mediaIncluded: false,
      }
    },
    async snapshot(_roomId, atSeq) {
      const requested = BigInt(atSeq)
      const snap = requested === 0n ? 0n : (requested / BigInt(SNAPSHOT_INTERVAL)) * BigInt(SNAPSHOT_INTERVAL)
      const snapshot = snapshotAt(snap, list)
      return { ...snapshot, requestedSeq: atSeq }
    },
    async events(_roomId, afterSeq, untilSeq): Promise<EventPage> {
      const after = BigInt(afterSeq)
      const until = BigInt(untilSeq)
      const limit = 200n
      const end = until < after + limit ? until : after + limit
      const page = options.hideEvents
        ? []
        : list.filter(event => {
            const seq = BigInt(event.roomSeq)
            return seq > after && seq <= end
          })
      return { events: page, scannedThroughSeq: end.toString(), headSeq: until.toString(), hasMore: end < until }
    },
  }
}

function playerFor(list: RoomEvent[]): { player: ReplayPlayer; views: string[] } {
  const views: string[] = []
  const player = new ReplayPlayer({
    roomId: 'room',
    viewerId: 'student',
    source: sourceFor(list),
    onChange: view => views.push(view.status),
  })
  return { player, views }
}

describe('ReplayPlayer 打开与定位', () => {
  it('打开时定位到固定上界，并记录可回放区间', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    expect(player.view().manifest?.headSeq).toBe(String(TOTAL))
    expect(player.view().appliedSeq).toBe(String(TOTAL))
    expect(player.view().status).toBe('paused')
    expect(player.view().state.activeRound?.roundId).toBe(`r-${TOTAL}`)
  })

  it('在一千五百条事件中精确定位到指定序号', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    await player.seek('1234')
    expect(player.view().appliedSeq).toBe('1234')
    expect(player.view().status).toBe('paused')
    // 1234 之前的最后一个开题是 1230。
    expect(player.view().state.activeRound?.roundId).toBe('r-1230')

    await player.seek('5')
    expect(player.view().appliedSeq).toBe('5')
    expect(player.view().state.activeRound).toBeNull()
  })

  it('定位不越界：超过上界只提示错误，不改变当前位置', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    await player.seek('5')
    await player.seek('1501')
    expect(player.view().appliedSeq).toBe('5')
    expect(player.view().error).toContain('超过本次回放上界')
  })

  it('非法序号给出提示，不发起回放请求', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    const before = player.view()
    await player.seek('12a')
    expect(player.view().appliedSeq).toBe(before.appliedSeq)
    expect(player.view().error).toContain('十进制事件序号')
  })

  it('裁剪后允许边界快照，阻止继续后退或跳到已过期的序号', async () => {
    const list = makeEvents(220)
    const source = sourceFor(list)
    const manifest = await source.manifest('room')
    source.manifest = async () => ({ ...manifest, firstSeq: '201' })
    const player = new ReplayPlayer({ roomId: 'room', viewerId: 'student', source })
    await player.open()
    await player.seek('200')
    await player.step(-1)
    expect(player.view().appliedSeq).toBe('200')
    await player.seek('0')
    expect(player.view().error).toContain('保留期限')
    expect(player.view().appliedSeq).toBe('200')
  })

  it('分页游标停滞时报错，不能把缺页的回放判定为播完', async () => {
    const source = sourceFor(makeEvents(12))
    source.events = async () => ({ events: [], scannedThroughSeq: '0', headSeq: '12', hasMore: true })
    const player = new ReplayPlayer({ roomId: 'room', viewerId: 'student', source })
    await player.open()
    expect(player.view().status).toBe('error')
    expect(player.view().appliedSeq).toBe('0')
  })

  it('步进按序号精确移动', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    await player.seek('100')
    await player.step(1)
    expect(player.view().appliedSeq).toBe('101')
    await player.step(-1)
    expect(player.view().appliedSeq).toBe('100')
  })

  it('权限过滤导致事件为空时扫描上界仍然前进', async () => {
    const list = makeEvents(TOTAL)
    const player = new ReplayPlayer({
      roomId: 'room', viewerId: 'student', source: sourceFor(list, { hideEvents: true }),
    })
    await player.open()
    await player.seek('1234')
    expect(player.view().appliedSeq).toBe('1234')
    expect(player.view().status).toBe('paused')
  })
})

describe('ReplayPlayer 播放、暂停与倍速', () => {
  beforeEach(() => {
    vi.useFakeTimers()
  })
  afterEach(() => {
    vi.useRealTimers()
  })

  it('按 occurredAt 间隔播放，暂停后不再推进，继续从原位置接着走', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    await player.seek('10')
    await player.play()
    expect(player.view().status).toBe('playing')

    await vi.advanceTimersByTimeAsync(3000)
    expect(player.view().appliedSeq).toBe('13')

    player.pause()
    expect(player.view().status).toBe('paused')
    await vi.advanceTimersByTimeAsync(5000)
    expect(player.view().appliedSeq).toBe('13')

    await player.play()
    await vi.advanceTimersByTimeAsync(1000)
    expect(player.view().appliedSeq).toBe('14')
    player.pause()
  })

  it('倍速改变间隔，播放中切换倍速按剩余时间换算', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    await player.seek('10')
    player.setSpeed(2)
    await player.play()
    await vi.advanceTimersByTimeAsync(500)
    expect(player.view().appliedSeq).toBe('11')

    // 下一条原本还要等 500ms（2x）；切回 1x 后剩余时间变成 1000ms。
    player.setSpeed(1)
    await vi.advanceTimersByTimeAsync(900)
    expect(player.view().appliedSeq).toBe('11')
    await vi.advanceTimersByTimeAsync(100)
    expect(player.view().appliedSeq).toBe('12')
    player.pause()
  })

  it('最后一页对学生不可见时仍然播放到上界', async () => {
    const source = sourceFor(makeEvents(220), { hideEvents: true })
    const player = new ReplayPlayer({ roomId: 'room', viewerId: 'student', source })
    await player.open()
    await player.seek('0')
    await player.play()
    expect(player.view().appliedSeq).toBe('220')
    expect(player.view().status).toBe('paused')
    expect(player.view().state.activeRound).toBeNull()
  })

  it('播放到上界后自动停在末尾，不会越界', async () => {
    const { player } = playerFor(makeEvents(TOTAL))
    await player.open()
    await player.seek('1498')
    await player.play()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(player.view().appliedSeq).toBe(String(TOTAL))
    expect(player.view().status).toBe('paused')

    await player.play()
    expect(player.view().appliedSeq).toBe(String(TOTAL))
  })
})
