import type { components } from './generated'
import { observeServerTime } from './server-clock'
export type User = components['schemas']['User']
export type Session = components['schemas']['Session']
type ErrorBody = components['schemas']['ApiError']
type Envelope<T> = { code: 'OK'; data: T; requestId: string; serverTime: string }
export class ApiFailure extends Error {
  constructor(public status: number, public code: string, message: string, public requestId?: string, public retryAfter?: string | null) { super(message) }
}
let csrfToken: string | undefined
export function resetCsrf() { csrfToken = undefined }
export function newOperationKey(): string { return crypto.randomUUID() }
export async function refreshCsrf(): Promise<string> {
  const value = await request<components['schemas']['Csrf']>('/auth/csrf')
  csrfToken = value.csrfToken
  return csrfToken
}
export async function request<T>(path: string, options: {
  method?: 'GET' | 'POST' | 'PATCH' | 'PUT' | 'DELETE'; body?: unknown; idempotencyKey?: string; signal?: AbortSignal
} = {}): Promise<T> {
  const method = options.method ?? 'GET'
  if (!path.startsWith('/') || path.startsWith('//') || path.includes('://')) throw new Error('只接受本站 API 相对路径')
  const headers = new Headers({ Accept: 'application/json' })
  if (method !== 'GET') {
    headers.set('X-CSRF-Token', csrfToken ?? await refreshCsrf())
    if (!path.startsWith('/auth/')) {
      if (!options.idempotencyKey) throw new Error('写操作必须传入并保存同一逻辑操作的幂等键')
      headers.set('Idempotency-Key', options.idempotencyKey)
    }
  }
  if (options.body !== undefined) headers.set('Content-Type', 'application/json')
  // 本层不自动重试业务写入。超时后由业务组件保留请求体和原幂等键进行核对。
  const response = await fetch('/api/v1' + path, { method, credentials: 'same-origin', headers,
    body: options.body === undefined ? undefined : JSON.stringify(options.body), signal: options.signal })
  const payload: unknown = await response.json().catch(() => null)
  if (!response.ok) {
    const error = payload as Partial<ErrorBody> | null
    if (response.status === 401 || error?.code === 'CSRF_INVALID') resetCsrf()
    throw new ApiFailure(response.status, error?.code ?? 'GATEWAY_ERROR', error?.message ?? `请求失败（HTTP ${response.status}）`, error?.requestId, response.headers.get('Retry-After'))
  }
  if (!payload || (payload as Envelope<T>).code !== 'OK') throw new ApiFailure(response.status, 'INVALID_RESPONSE', '响应不符合接口契约')
  const envelope = payload as Envelope<T>
  // 每个成功响应都校准一次服务端时间，供倒计时与截止判断使用。
  observeServerTime(envelope.serverTime)
  return envelope.data
}
export async function login(username: string, password: string): Promise<Session> {
  const value = await request<Session>('/auth/login', { method: 'POST', body: { username, password } })
  csrfToken = value.csrfToken
  return value
}
export async function logout(): Promise<void> { await request('/auth/logout', { method: 'POST' }); resetCsrf() }
