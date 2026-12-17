import { onBeforeUnmount, shallowRef } from 'vue'
import { ReplayPlayer, type ReplayPlayerView } from './replay-player'
import { httpReplaySource } from './replay-source'
import { emptyReplayState } from './replay-state'

export interface UseReplayPlayerOptions {
  /** 教师页与学生页都用同一个课堂标识。 */
  roomId: string
  viewerId: string
  speed?: number
}

/**
 * 页面侧的薄封装：把 {@link ReplayPlayer} 的视图同步到 Vue ref，并在卸载时停止计时器。
 * 教师页与学生页各用自己的路由与布局，但播放、暂停、倍速和精确事件定位都走这里。
 */
export function useReplayPlayer(options: UseReplayPlayerOptions) {
  const view = shallowRef<ReplayPlayerView>({
    manifest: null,
    state: emptyReplayState(),
    appliedSeq: '0',
    status: 'idle',
    speed: options.speed ?? 1,
    error: '',
  })
  const player = new ReplayPlayer({
    roomId: options.roomId,
    viewerId: options.viewerId,
    source: httpReplaySource,
    speed: options.speed,
    onChange: next => {
      view.value = next
    },
  })
  onBeforeUnmount(() => player.dispose())
  return { view, player }
}
