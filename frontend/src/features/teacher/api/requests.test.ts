import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { resetCsrf } from '../../../shared/api/client'
import { createRoom, listMyRooms, readEvents } from './requests'

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ code: 'OK', data, requestId: 'request-1', serverTime: '2026-12-05T08:00:00.000Z' }), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  })
}

beforeEach(() => resetCsrf())
afterEach(() => vi.unstubAllGlobals())

it('课堂列表按契约拼接默认分页与状态过滤', async () => {
  const fetchMock = vi.fn().mockResolvedValueOnce(envelope({ items: [], nextCursor: null }))
  vi.stubGlobal('fetch', fetchMock)
  await listMyRooms({ state: 'RUNNING' })
  expect(fetchMock.mock.calls[0]?.[0]).toBe('/api/v1/rooms?limit=20&state=RUNNING')
})

it('建课请求携带 CSRF、幂等键与请求体', async () => {
  const fetchMock = vi
    .fn()
    .mockResolvedValueOnce(envelope({ csrfToken: 'csrf-token-value' }))
    .mockResolvedValueOnce(
      envelope({
        roomId: 'room-1',
        title: '数据库事务',
        ownerId: 'teacher-1',
        state: 'CREATED',
        version: 1,
        capacity: 30,
        joinCode: '123456',
        createdAt: '2026-12-05T08:00:00.000Z',
        endedAt: null,
      }),
    )
  vi.stubGlobal('fetch', fetchMock)

  const room = await createRoom({ title: '数据库事务', capacity: 30 }, 'operation-key')

  expect(room.joinCode).toBe('123456')
  const [, init] = fetchMock.mock.calls[1] ?? []
  expect(init?.method).toBe('POST')
  expect((init?.headers as Headers).get('Idempotency-Key')).toBe('operation-key')
  expect((init?.headers as Headers).get('X-CSRF-Token')).toBe('csrf-token-value')
  expect(init?.body).toBe('{"title":"数据库事务","capacity":30}')
})

it('事件补齐省略可选 untilSeq，序号以字符串传递', async () => {
  const fetchMock = vi.fn().mockResolvedValueOnce(envelope({ events: [], scannedThroughSeq: '0', headSeq: '0', hasMore: false }))
  vi.stubGlobal('fetch', fetchMock)
  await readEvents('room-1', { afterSeq: '0' })
  expect(fetchMock.mock.calls[0]?.[0]).toBe('/api/v1/rooms/room-1/events?afterSeq=0&limit=200')
})
