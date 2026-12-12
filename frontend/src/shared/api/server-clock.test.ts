import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { observeServerTime, remainingMs, resetServerClock, serverNow } from './server-clock'

describe('server clock', () => {
  let now = 0

  beforeEach(() => {
    now = 0
    resetServerClock()
    vi.spyOn(performance, 'now').mockImplementation(() => now)
  })

  afterEach(() => {
    vi.restoreAllMocks()
    resetServerClock()
  })

  it('没有校准过任何响应时退回本地时钟', () => {
    vi.spyOn(Date, 'now').mockReturnValue(1234)
    expect(serverNow()).toBe(1234)
    vi.restoreAllMocks()
  })

  it('按单调时钟推进服务端时间，不受本地系统时间改动影响', () => {
    now = 100
    observeServerTime('2026-12-12T00:01:00.000Z')
    const anchor = Date.parse('2026-12-12T00:01:00.000Z')
    expect(serverNow()).toBe(anchor)

    // 用户把系统时间改早了 1 小时：单调时钟仍前进 5 秒。
    now = 5100
    expect(serverNow()).toBe(anchor + 5000)

    now = 2100
    expect(remainingMs('2026-12-12T00:01:10.000Z')).toBe(8000)
  })

  it('非法时间按已截止处理，避免显示 NaN', () => {
    observeServerTime('2026-12-12T00:01:00.000Z')
    expect(remainingMs('not-a-date')).toBe(0)
  })
})
