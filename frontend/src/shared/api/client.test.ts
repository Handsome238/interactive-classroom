import { afterEach, expect, it, vi } from 'vitest'
import { request, resetCsrf, ApiFailure } from './client'
afterEach(() => { vi.unstubAllGlobals(); resetCsrf() })
it('写请求带 CSRF 和调用者保存的幂等键', async () => {
  const fetchMock = vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({ code: 'OK', data: { csrfToken: 'token' } })))
    .mockResolvedValueOnce(new Response(JSON.stringify({ code: 'OK', data: {} })))
  vi.stubGlobal('fetch', fetchMock)
  await request('/rooms', { method: 'POST', body: { title: '课堂' }, idempotencyKey: 'stable-key' })
  const headers = fetchMock.mock.calls[1]![1].headers as Headers
  expect(headers.get('X-CSRF-Token')).toBe('token'); expect(headers.get('Idempotency-Key')).toBe('stable-key')
})
it('网关非 JSON 错误保留 HTTP 状态', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('Bad gateway', { status: 502 })))
  await expect(request('/rooms')).rejects.toMatchObject({ status: 502, code: 'GATEWAY_ERROR' } satisfies Partial<ApiFailure>)
})
