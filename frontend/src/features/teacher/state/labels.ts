import type { RoomState, Round } from '../api/requests'

export const ROOM_STATE_LABEL: Record<RoomState, string> = {
  CREATED: '未开始',
  RUNNING: '进行中',
  ENDED: '已结束',
}

export const ROUND_STATE_LABEL: Record<Round['state'], string> = {
  DRAFT: '已备题',
  OPEN: '进行中',
  CLOSED: '已截止',
  REVEALED: '已公布',
}

export const MEMBERSHIP_LABEL: Record<string, string> = {
  JOINED: '在课堂',
  LEFT: '已离开',
  KICKED: '已移出',
}

/** 服务端时间按 UTC 传输，界面按浏览器本地时区显示。 */
export function formatDateTime(value: string | null | undefined): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleString('zh-CN', { hour12: false })
}
