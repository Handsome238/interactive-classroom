import { ref, type Ref } from 'vue'
import { ApiFailure } from '../../../shared/api/client'
import type { components } from '../../../shared/api/generated'

type Answer = components['schemas']['Answer']

/**
 * 计划书 7.2 要求的四态：待提交 / 正在确认 / 已提交 / 本轮已截止。
 * `ineligible` 与 `invalid` 是错误分支，界面各自给出说明。
 */
export type SubmitPhase = 'idle' | 'submitting' | 'submitted' | 'closed' | 'ineligible' | 'invalid'

/** 0.5、1、2、4、5 秒，之后维持 5 秒上限（计划书 5.6）。 */
const BACKOFF = [500, 1000, 2000, 4000, 5000]

export function backoffDelay(attempt: number): number {
  return BACKOFF[Math.min(attempt, BACKOFF.length - 1)]
}

export type FailureOutcome = {
  /** 终止本次提交；否则按退避重试。 */
  terminal: boolean
  phase: SubmitPhase
  /** 终止后仍应查询服务端是否已有作答（例如重复提交）。 */
  reconcile: boolean
  message: string
}

export function classifySubmissionFailure(error: unknown): FailureOutcome {
  if (error instanceof ApiFailure) {
    switch (error.code) {
      case 'ANSWER_ALREADY_SUBMITTED':
        return { terminal: true, phase: 'submitted', reconcile: true, message: '本轮已有作答记录' }
      case 'ROUND_CLOSED':
        return { terminal: true, phase: 'closed', reconcile: false, message: '本轮已截止，未能提交' }
      case 'NOT_ELIGIBLE':
        return { terminal: true, phase: 'ineligible', reconcile: false, message: '本轮不参与作答' }
      case 'OPTION_INVALID':
        return { terminal: true, phase: 'invalid', reconcile: false, message: '选项已失效，请重新选择' }
      case 'IDEMPOTENCY_CONFLICT':
        return { terminal: true, phase: 'invalid', reconcile: false, message: '同一请求内容不一致，请重新提交' }
      case 'RATE_LIMITED':
        return { terminal: false, phase: 'idle', reconcile: false, message: '提交过于频繁，正在自动重试' }
      default:
        break
    }
    if (error.status === 401) {
      return { terminal: true, phase: 'idle', reconcile: false, message: '登录已失效，请重新登录' }
    }
    if (error.status === 403) {
      return { terminal: true, phase: 'ineligible', reconcile: false, message: '你没有本轮作答权限' }
    }
    if (error.status >= 500) {
      return { terminal: false, phase: 'idle', reconcile: false, message: '服务暂时不可用，正在重试' }
    }
    return { terminal: true, phase: 'invalid', reconcile: false, message: error.message }
  }
  // 超时、断网、网关错误：都可能已经落库，重试前必须先核对。
  return { terminal: false, phase: 'idle', reconcile: true, message: '网络中断，正在核对是否已提交' }
}

export type AnswerSubmitter = {
  phase: Ref<SubmitPhase>
  message: Ref<string>
  /** 提交并返回服务端回执；未成功提交时返回 null。 */
  send(optionIds: string[], key: string): Promise<Answer | null>
  /** 查询服务端是否已有本人作答（断线恢复、刷新后调用）。 */
  reconcile(): Promise<Answer | null>
  reset(): void
}

/**
 * 作答提交状态机。
 *
 * 幂等键由调用方提供并持久化（`beginOperation` 写在 sessionStorage），因此重试、
 * 刷新、重连后仍然是同一个键：服务端只会有一条答案记录。
 *
 * 每次重试前先 `readMine()` 核对：请求可能已经生效、只是响应丢了。这正是
 * 「不让一次网络重试变成第二次作答」的实现方式。
 */
export function createAnswerSubmitter(deps: {
  submit: (optionIds: string[], key: string, signal: AbortSignal) => Promise<Answer>
  readMine: (signal: AbortSignal) => Promise<Answer | null>
  sleep?: (ms: number) => Promise<void>
  attempts?: number
}): AnswerSubmitter {
  const phase = ref<SubmitPhase>('idle')
  const message = ref('')
  const sleep = deps.sleep ?? (ms => new Promise<void>(resolve => { window.setTimeout(resolve, ms) }))
  const attempts = deps.attempts ?? 6
  let controller = new AbortController()
  let inFlight = false

  async function reconcile(): Promise<Answer | null> {
    const { signal } = controller
    try {
      const answer = await deps.readMine(signal)
      return signal.aborted ? null : answer
    } catch {
      // 核对失败不改状态：网络仍然不通时继续按原状态展示。
      return null
    }
  }

  async function send(optionIds: string[], key: string): Promise<Answer | null> {
    if (inFlight || optionIds.length === 0) return null
    const { signal } = controller
    const selected = [...optionIds]
    inFlight = true
    phase.value = 'submitting'
    message.value = ''

    try {
      for (let attempt = 0; attempt < attempts; attempt++) {
        try {
          const answer = await deps.submit(selected, key, signal)
          if (signal.aborted) return null
          message.value = ''
          phase.value = 'submitted'
          return answer
        } catch (error) {
          if (signal.aborted) return null
          const outcome = classifySubmissionFailure(error)
          message.value = outcome.message
          if (outcome.terminal) {
            phase.value = outcome.phase
            if (outcome.reconcile) {
              const found = await reconcile()
              if (signal.aborted) return null
              if (found) {
                phase.value = 'submitted'
                return found
              }
            }
            return null
          }
          if (attempt === attempts - 1) {
            phase.value = 'idle'
            return null
          }
          const seconds = error instanceof ApiFailure ? Number(error.retryAfter) : 0
          const delay = Number.isFinite(seconds) ? Math.min(seconds * 1000, 2147483647) : 0
          await sleep(Math.max(backoffDelay(attempt), delay))
          if (signal.aborted) return null
          const found = await reconcile()
          if (signal.aborted) return null
          if (found) {
            phase.value = 'submitted'
            message.value = ''
            return found
          }
        }
      }
      phase.value = 'idle'
      return null
    } finally {
      if (!signal.aborted) inFlight = false
    }
  }

  return {
    phase,
    message,
    send,
    reconcile,
    reset() {
      controller.abort()
      controller = new AbortController()
      inFlight = false
      phase.value = 'idle'
      message.value = ''
    },
  }
}
