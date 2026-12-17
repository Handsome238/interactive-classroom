import { request } from '../../shared/api/client'
import type { components } from '../../shared/api/generated'

export type ReplayManifest = components['schemas']['ReplayManifest']
export type ReplaySnapshot = components['schemas']['ReplaySnapshot']
export type EventPage = components['schemas']['EventPage']

/**
 * 回放需要的最小数据源。测试用内存实现替换它，页面与 E 的教师页共用同一份控制器。
 * 三个调用分别对应接口文档 6.3 的三步：固定上界、定位快照、按页补齐。
 */
export interface ReplaySource {
  manifest(roomId: string): Promise<ReplayManifest>
  snapshot(roomId: string, atSeq: string): Promise<ReplaySnapshot>
  events(roomId: string, afterSeq: string, untilSeq: string): Promise<EventPage>
}

export const httpReplaySource: ReplaySource = {
  manifest: roomId => request<ReplayManifest>(`/rooms/${roomId}/replay`),
  snapshot: (roomId, atSeq) => request<ReplaySnapshot>(`/rooms/${roomId}/replay/snapshot?atSeq=${atSeq}`),
  events: (roomId, afterSeq, untilSeq) =>
    request<EventPage>(`/rooms/${roomId}/events?afterSeq=${afterSeq}&untilSeq=${untilSeq}&limit=200`),
}
