import { describe, expect, it, vi } from 'vitest'
import { ApiFailure } from '../../../shared/api/client'
import { backoffDelay, classifySubmissionFailure, createAnswerSubmitter } from './answer-submit'

const answer = {
  answerId: 'a1', roundId: 'r1', selectedOptionIds: ['opt_a'],
  acceptedAt: '2026-12-12T00:00:10.000Z', roomSeq: '9', isCorrect: null,
}

function failure(code: string, status = 409): ApiFailure {
  return new ApiFailure(status, code, code)
}

function submitter(overrides: Partial<Parameters<typeof createAnswerSubmitter>[0]> = {}) {
  return createAnswerSubmitter({
    submit: vi.fn().mockResolvedValue(answer),
    readMine: vi.fn().mockResolvedValue(null),
    sleep: vi.fn().mockResolvedValue(undefined),
    ...overrides,
  })
}

describe('answer submit', () => {
  it('提交成功进入已提交，并带走服务端回执', async () => {
    const created = submitter()
    const result = await created.send(['opt_a'], 'key-1')
    expect(result).toEqual(answer)
    expect(created.phase.value).toBe('submitted')
  })

  it('已截止是终止状态，不再重试', async () => {
    const submit = vi.fn().mockRejectedValue(failure('ROUND_CLOSED'))
    const created = submitter({ submit })
    const result = await created.send(['opt_a'], 'key-1')
    expect(result).toBeNull()
    expect(created.phase.value).toBe('closed')
    expect(submit).toHaveBeenCalledTimes(1)
  })

  it('网络中断后先核对：已经落库就不再重发', async () => {
    const submit = vi.fn().mockRejectedValue(new TypeError('Failed to fetch'))
    const readMine = vi.fn().mockResolvedValue(answer)
    const created = submitter({ submit, readMine })

    const result = await created.send(['opt_a'], 'key-1')
    expect(result).toEqual(answer)
    expect(created.phase.value).toBe('submitted')
    expect(submit).toHaveBeenCalledTimes(1)
  })

  it('核对不到回执时用同一个幂等键按退避重试', async () => {
    const submit = vi.fn()
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce(answer)
    const readMine = vi.fn().mockResolvedValue(null)
    const sleep = vi.fn().mockResolvedValue(undefined)
    const created = submitter({ submit, readMine, sleep })

    const result = await created.send(['opt_a'], 'key-1')
    expect(result).toEqual(answer)
    expect(submit).toHaveBeenCalledTimes(2)
    expect(submit.mock.calls[0][1]).toBe('key-1')
    expect(submit.mock.calls[1][1]).toBe('key-1')
    expect(sleep).toHaveBeenCalledWith(500)
    expect(readMine).toHaveBeenCalledTimes(1)
  })

  it('重复提交回执触发核对，取回原有的那条答案', async () => {
    const submit = vi.fn().mockRejectedValue(failure('ANSWER_ALREADY_SUBMITTED'))
    const readMine = vi.fn().mockResolvedValue(answer)
    const created = submitter({ submit, readMine })

    const result = await created.send(['opt_a'], 'key-1')
    expect(result).toEqual(answer)
    expect(created.phase.value).toBe('submitted')
  })

  it('无资格与选项失效分别落到对应状态，且不重试', async () => {
    const ineligible = submitter({ submit: vi.fn().mockRejectedValue(failure('NOT_ELIGIBLE', 403)) })
    expect(await ineligible.send(['opt_a'], 'key-1')).toBeNull()
    expect(ineligible.phase.value).toBe('ineligible')

    const invalid = submitter({ submit: vi.fn().mockRejectedValue(failure('OPTION_INVALID', 400)) })
    expect(await invalid.send(['opt_a'], 'key-1')).toBeNull()
    expect(invalid.phase.value).toBe('invalid')
  })

  it('空选择不发起请求', async () => {
    const submit = vi.fn()
    const created = submitter({ submit })
    expect(await created.send([], 'key-1')).toBeNull()
    expect(submit).not.toHaveBeenCalled()
  })

  it('退避序列符合 0.5、1、2、4、5 秒并封顶', () => {
    expect([0, 1, 2, 3, 4, 9].map(backoffDelay)).toEqual([500, 1000, 2000, 4000, 5000, 5000])
  })

  it('未知错误按可重试处理，5xx 也重试', () => {
    expect(classifySubmissionFailure(new TypeError('boom')).terminal).toBe(false)
    expect(classifySubmissionFailure(failure('INTERNAL_ERROR', 500)).terminal).toBe(false)
    expect(classifySubmissionFailure(failure('RATE_LIMITED', 429)).terminal).toBe(false)
  })
})

describe('跨轮作答保护', () => {
  it('切题中止旧重试，新题可立即提交，旧任务不能覆盖新状态', async () => {
    let resume!: () => void
    const sleep = vi.fn(() => new Promise<void>(resolve => { resume = resolve }))
    const submit = vi.fn().mockRejectedValueOnce(failure('UNAVAILABLE', 503)).mockResolvedValue(answer)
    const readMine = vi.fn()
    const task = submitter({ sleep, submit, readMine })
    const old = task.send(['opt_b'], 'old')
    await vi.waitFor(() => expect(sleep).toHaveBeenCalled())
    task.reset()
    expect(submit.mock.calls[0][2].aborted).toBe(true)
    expect(await task.send(['opt_a'], 'new')).toEqual(answer)
    resume()
    expect(await old).toBeNull()
    expect(readMine).not.toHaveBeenCalled()
    expect(submit).toHaveBeenCalledTimes(2)
    expect(task.phase.value).toBe('submitted')
  })

  it('离开页面后忽略已在途的回执和查询', async () => {
    const task = submitter({ readMine: async () => answer })
    const send = task.send(['opt_a'], 'old')
    const read = task.reconcile()
    task.reset()
    expect(await Promise.all([send, read])).toEqual([null, null])
    expect(task.phase.value).toBe('idle')
  })

  it('按 Retry-After 等待并使用点击时的选项', async () => {
    const submit = vi.fn().mockRejectedValueOnce(new ApiFailure(429, 'RATE_LIMITED', '', undefined, '1'))
      .mockResolvedValue(answer)
    const sleep = vi.fn().mockResolvedValue(undefined)
    const ids = ['opt_a']
    const pending = submitter({ submit, sleep }).send(ids, 'key')
    ids[0] = 'opt_b'
    await pending
    expect(sleep).toHaveBeenCalledWith(1000)
    expect(submit.mock.calls[1][0]).toEqual(['opt_a'])
  })
})
