import { ApiFailure } from '../../shared/api/client'
import type { RoomEvent } from '../../shared/realtime/protocol'
import { applyReplayEvents, emptyReplayState, replayFromSnapshot, type ReplayState } from './replay-state'
import type { ReplayManifest, ReplaySource } from './replay-source'

export const REPLAY_SPEEDS = [0.5, 1, 2, 4] as const

export type ReplayStatus = 'idle' | 'loading' | 'paused' | 'playing' | 'error'

export interface ReplayPlayerView {
  manifest: ReplayManifest | null
  state: ReplayState
  /** 当前已经完全应用到的序号；等于 headSeq 表示已经到末尾。 */
  appliedSeq: string
  status: ReplayStatus
  speed: number
  error: string
}

export interface ReplayPlayerOptions {
  roomId: string
  viewerId: string
  source: ReplaySource
  speed?: number
  onChange?: (view: ReplayPlayerView) => void
}

const SEQ = /^(0|[1-9][0-9]*)$/
// 第一条保留事件前的快照同样可以定位，序号始终使用十进制字符串。
export function replayStart(manifest: ReplayManifest): bigint {
  const first = BigInt(manifest.firstSeq)
  return first > 0n ? first - 1n : 0n
}

function nextCursor(current: string, scanned: string, target: string): string {
  if (!SEQ.test(scanned) || BigInt(scanned) <= BigInt(current) || BigInt(scanned) > BigInt(target)) {
    throw new Error('回放事件分页游标无效')
  }
  return scanned
}

function occurredAtOf(event: RoomEvent): number {
  const value = Date.parse(event.occurredAt)
  return Number.isFinite(value) ? value : Number.NaN
}

/** 把回放的失败翻成用户可读的提示；页面只负责显示。 */
export function describeReplayFailure(error: unknown): string {
  if (error instanceof ApiFailure) {
    if (error.code === 'CURSOR_EXPIRED') return '这部分历史已被清理，请重新打开回放。'
    if (error.code === 'CURSOR_AHEAD') return '目标位置超出本次回放上界，请重新打开回放。'
    if (error.status === 403) return '你没有这个课堂的回放权限。'
    return error.message
  }
  return '回放加载失败，请重试。'
}

/**
 * 回放播放控制器：固定上界、按序号定位、按 occurredAt 的间隔播放，支持暂停与倍速。
 *
 * - 状态只按 roomSeq 顺序推进；同一时间戳的事件依次应用，不会因排序打乱。
 * - 定位只依赖后端「最近快照 + 分页事件」，可从任意序号跳到任意序号。
 * - 不依赖 Vue，E/F 的页面可以各自包一层界面；测试用内存数据源直接驱动。
 */
export class ReplayPlayer {
  private readonly roomId: string
  private readonly viewerId: string
  private readonly source: ReplaySource
  private readonly onChange?: (view: ReplayPlayerView) => void

  private manifest: ReplayManifest | null = null
  private state: ReplayState = emptyReplayState()
  private appliedSeq = '0'
  private status: ReplayStatus = 'idle'
  private speedValue: number
  private errorText = ''
  private pending: RoomEvent[] = []
  private fetchedThrough = '0'
  private lastOccurredAt: number | null = null
  private timer: ReturnType<typeof setTimeout> | null = null
  private dueAt = 0
  /** 每次定位、播放、暂停都会递增；在途的异步结果只有最新一代可以落地。 */
  private generation = 0

  constructor(options: ReplayPlayerOptions) {
    this.roomId = options.roomId
    this.viewerId = options.viewerId
    this.source = options.source
    this.speedValue = options.speed ?? 1
    this.onChange = options.onChange
  }

  view(): ReplayPlayerView {
    return {
      manifest: this.manifest,
      state: this.state,
      appliedSeq: this.appliedSeq,
      status: this.status,
      speed: this.speedValue,
      error: this.errorText,
    }
  }

  /** 打开回放并定位到本次上界；之后的上界固定，公布新内容需要重新打开。 */
  async open(): Promise<void> {
    this.stopTimer()
    const generation = ++this.generation
    this.errorText = ''
    this.setStatus('loading')
    try {
      const manifest = await this.source.manifest(this.roomId)
      if (generation !== this.generation) return
      this.manifest = manifest
      if (manifest.headSeq === '0') {
        this.state = emptyReplayState()
        this.appliedSeq = '0'
        this.fetchedThrough = '0'
        this.pending = []
        this.lastOccurredAt = null
        this.setStatus('paused')
        return
      }
      await this.loadAt(manifest.headSeq, generation)
    } catch (error) {
      if (generation === this.generation) this.fail(error)
    }
  }

  /** 精确定位到某个事件序号；序号须在可回放区间内。 */
  async seek(seq: string): Promise<void> {
    const manifest = this.manifest
    if (!manifest) return
    if (!SEQ.test(seq)) {
      this.errorText = '请输入非负的十进制事件序号。'
      this.emit()
      return
    }
    if (BigInt(seq) < replayStart(manifest)) {
      this.errorText = '目标序号已超过历史保留期限，请选择较新的位置。'
      this.emit()
      return
    }
    if (BigInt(seq) > BigInt(manifest.headSeq)) {
      this.errorText = '目标序号超过本次回放上界，请重新打开回放。'
      this.emit()
      return
    }
    this.generation++
    const generation = this.generation
    this.stopTimer()
    this.errorText = ''
    this.setStatus('loading')
    try {
      await this.loadAt(seq, generation)
    } catch (error) {
      if (generation === this.generation) this.fail(error)
    }
  }

  /** 精确步进；step(-1) / step(1) 分别定位到上一个/下一个序号。 */
  async step(delta: -1 | 1): Promise<void> {
    const manifest = this.manifest
    if (!manifest) return
    const next = BigInt(this.appliedSeq) + BigInt(delta)
    if (next < replayStart(manifest) || next > BigInt(manifest.headSeq)) return
    await this.seek(next.toString())
  }

  /** 从当前序号开始播放；到达上界后停在末尾。 */
  async play(): Promise<void> {
    const manifest = this.manifest
    if (!manifest || manifest.headSeq === '0') return
    if (this.status === 'playing' || this.status === 'loading') return
    if (BigInt(this.appliedSeq) >= BigInt(manifest.headSeq)) return
    const generation = ++this.generation
    this.errorText = ''
    this.setStatus('loading')
    try {
      await this.preload(generation)
      if (generation !== this.generation) return
      this.setStatus('playing')
      this.scheduleNext()
    } catch (error) {
      if (generation === this.generation) this.fail(error)
    }
  }

  pause(): void {
    if (this.status !== 'playing' && this.status !== 'loading') return
    this.generation++
    this.stopTimer()
    this.setStatus('paused')
  }

  setSpeed(speed: number): void {
    if (!Number.isFinite(speed) || speed <= 0) return
    const previous = this.speedValue
    this.speedValue = speed
    if (this.status === 'playing' && this.timer !== null) {
      // 当前等待时间按旧倍速算，换算成新倍速下应等待的剩余时间。
      const remaining = Math.max(0, this.dueAt - Date.now())
      const scaled = remaining * (previous / speed)
      this.stopTimer()
      this.dueAt = Date.now() + scaled
      this.timer = setTimeout(() => this.tick(), scaled)
    }
    this.emit()
  }

  dispose(): void {
    this.generation++
    this.stopTimer()
  }

  private async loadAt(target: string, generation: number): Promise<void> {
    const located = await this.source.snapshot(this.roomId, target)
    if (generation !== this.generation) return
    let replay = replayFromSnapshot(located.snapshot)
    let cursor = located.snapshotSeq
    if (!SEQ.test(cursor) || BigInt(cursor) > BigInt(target)) throw new Error('回放快照超出目标序号')
    let lastOccurredAt: number | null = null
    while (BigInt(cursor) < BigInt(target)) {
      const result = await this.source.events(this.roomId, cursor, target)
      if (generation !== this.generation) return
      replay = applyReplayEvents(replay, result.events, this.viewerId)
      if (result.events.length > 0) {
        const at = occurredAtOf(result.events[result.events.length - 1])
        if (Number.isFinite(at)) lastOccurredAt = at
      }
      cursor = nextCursor(cursor, result.scannedThroughSeq, target)
    }
    this.state = replay
    this.appliedSeq = cursor
    this.fetchedThrough = cursor
    this.pending = []
    this.lastOccurredAt = lastOccurredAt
    this.stopTimer()
    this.setStatus('paused')
  }

  /** 预取 (appliedSeq, headSeq] 的全部可见事件；失败由 play() 的 catch 处理。 */
  private async preload(generation: number): Promise<void> {
    const manifest = this.manifest
    if (!manifest) return
    let cursor = this.fetchedThrough
    while (BigInt(cursor) < BigInt(manifest.headSeq)) {
      const result = await this.source.events(this.roomId, cursor, manifest.headSeq)
      if (generation !== this.generation) return
      cursor = nextCursor(cursor, result.scannedThroughSeq, manifest.headSeq)
      this.pending.push(...result.events)
      this.fetchedThrough = cursor
    }
  }

  private scheduleNext(): void {
    if (this.status !== 'playing') return
    const next = this.pending[0]
    if (!next) {
      this.finishPlayback()
      return
    }
    let delay = 0
    const at = occurredAtOf(next)
    if (this.lastOccurredAt !== null && Number.isFinite(at)) {
      delay = Math.max(0, at - this.lastOccurredAt) / this.speedValue
    }
    this.dueAt = Date.now() + delay
    this.timer = setTimeout(() => this.tick(), delay)
  }

  private tick(): void {
    this.timer = null
    if (this.status !== 'playing') return
    const next = this.pending.shift()
    if (!next) {
      this.finishPlayback()
      return
    }
    this.state = applyReplayEvents(this.state, [next], this.viewerId)
    this.appliedSeq = next.roomSeq
    const at = occurredAtOf(next)
    if (Number.isFinite(at)) this.lastOccurredAt = at
    this.emit()
    this.scheduleNext()
  }

  private finishPlayback(): void {
    // 末尾事件可能全部属于其他学生。可见队列播完后仍要推进到已扫描的上界。
    this.appliedSeq = this.fetchedThrough
    this.stopTimer()
    this.setStatus('paused')
  }

  private fail(error: unknown): void {
    this.stopTimer()
    this.errorText = describeReplayFailure(error)
    this.setStatus('error')
  }

  private setStatus(status: ReplayStatus): void {
    this.status = status
    this.emit()
  }

  private stopTimer(): void {
    if (this.timer !== null) {
      clearTimeout(this.timer)
      this.timer = null
    }
  }

  private emit(): void {
    this.onChange?.(this.view())
  }
}
