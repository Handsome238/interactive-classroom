/**
 * 服务端时间基准。
 *
 * 每个成功响应都带 `serverTime`。收到时记下一次「服务端墙钟 ↔ 单调时钟」的锚点，
 * 之后一律用 `performance.now()` 推进：浏览器系统时间被用户改动不会影响倒计时，
 * 也不会因为页面在后台被节流而少算时间。
 *
 * 还没有任何响应时退回本地时钟（首屏极短窗口内使用）。
 */
let anchor: { server: number; perf: number } | null = null

export function observeServerTime(iso: string): void {
  const server = Date.parse(iso)
  if (Number.isNaN(server)) return
  anchor = { server, perf: performance.now() }
}

/** 当前服务端时间估计（毫秒）。 */
export function serverNow(): number {
  if (!anchor) return Date.now()
  return anchor.server + (performance.now() - anchor.perf)
}

/** 距离服务端截止时刻还有多少毫秒；非法时间返回 0。 */
export function remainingMs(deadlineAt: string): number {
  const deadline = Date.parse(deadlineAt)
  return Number.isNaN(deadline) ? 0 : deadline - serverNow()
}

/** 仅用于测试重置锚点。 */
export function resetServerClock(): void {
  anchor = null
}
