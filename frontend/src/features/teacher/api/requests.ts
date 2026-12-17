import type { components } from '../../../shared/api/generated'
import { request } from '../../../shared/api/client'

type Schemas = components['schemas']

export type Room = Schemas['Room']
export type RoomState = Room['state']
export type RoomWrite = Schemas['RoomWrite']
export type RoomUpdate = Schemas['RoomUpdate']
export type RoomPage = Schemas['RoomPage']
export type Member = Schemas['Member']
export type Membership = Schemas['Membership']
export type MemberPage = Schemas['MemberPage']
export type Snapshot = Schemas['Snapshot']
export type KnowledgePoint = Schemas['KnowledgePoint']
export type KnowledgePointInput = Schemas['KnowledgePointInput']
export type KnowledgePointList = Schemas['KnowledgePointList']
export type Question = Schemas['Question']
export type QuestionWrite = Schemas['QuestionWrite']
export type QuestionUpdate = Schemas['QuestionUpdate']
export type QuestionPage = Schemas['QuestionPage']
export type Round = Schemas['Round']
export type RoundCreate = Schemas['RoundCreate']
export type RoundPage = Schemas['RoundPage']
export type Statistics = Schemas['Statistics']
export type AnswerPage = Schemas['AnswerPage']
export type HandList = Schemas['HandList']
export type Call = Schemas['Call']
export type CallCreate = Schemas['CallCreate']
export type CallAction = Schemas['CallAction']
export type RtcConfig = Schemas['RtcConfig']
export type TextMessage = Schemas['TextMessage']
export type TextMessageInput = Schemas['TextMessageInput']
export type EventPage = Schemas['EventPage']
export type ReplayManifest = Schemas['ReplayManifest']
export type ReplaySnapshot = Schemas['ReplaySnapshot']
export type Diagnostics = Schemas['Diagnostics']
export type RetestComparison = Schemas['RetestComparison']
export type Observability = Schemas['Observability']
export type TelemetryInput = Schemas['TelemetryInput']
export type Empty = Schemas['Empty']

/* 路径模板与接口文档一致；页面只通过本文件的函数访问后端。 */
const ROOM = (roomId = '{roomId}') => `/rooms/${roomId}`
const ROUND = (roomId = '{roomId}', roundId = '{roundId}') => `${ROOM(roomId)}/rounds/${roundId}`
const CALL = (roomId = '{roomId}', callId = '{callId}') => `${ROOM(roomId)}/calls/${callId}`
const QUESTION = (questionId = '{questionId}') => `/questions/${questionId}`
const HAND = (roomId = '{roomId}', suffix = '') => `${ROOM(roomId)}/hands${suffix}`

type QueryValue = string | number | boolean | undefined

function query(params: Record<string, QueryValue>): string {
  const search = new URLSearchParams()
  for (const [name, value] of Object.entries(params)) {
    if (value !== undefined) search.set(name, String(value))
  }
  const text = search.toString()
  return text ? `?${text}` : ''
}

export type PageQuery = { cursor?: string; limit?: number }
export type RoomQuery = PageQuery & { state?: RoomState }
export type QuestionQuery = PageQuery & { knowledgePointId?: string; archived?: boolean }

/* 课堂与成员：A 已实现，可直接联调。 */

export function listMyRooms(params: RoomQuery = {}): Promise<RoomPage> {
  return request<RoomPage>(`/rooms${query({ cursor: params.cursor, limit: params.limit ?? 20, state: params.state })}`)
}

export function createRoom(body: RoomWrite, key: string): Promise<Room> {
  return request<Room>('/rooms', { method: 'POST', body, idempotencyKey: key })
}

export function getRoom(roomId: string): Promise<Room> {
  return request<Room>(ROOM(roomId))
}

export function updateRoom(roomId: string, body: RoomUpdate, key: string): Promise<Room> {
  return request<Room>(ROOM(roomId), { method: 'PATCH', body, idempotencyKey: key })
}

export function startRoom(roomId: string, expectedVersion: number, key: string): Promise<Room> {
  return request<Room>(`${ROOM(roomId)}/start`, { method: 'POST', body: { expectedVersion }, idempotencyKey: key })
}

export function endRoom(roomId: string, expectedVersion: number, key: string): Promise<Room> {
  return request<Room>(`${ROOM(roomId)}/end`, { method: 'POST', body: { expectedVersion }, idempotencyKey: key })
}

export function listMembers(roomId: string, params: PageQuery = {}): Promise<MemberPage> {
  return request<MemberPage>(`${ROOM(roomId)}/members${query({ cursor: params.cursor, limit: params.limit ?? 20 })}`)
}

export function kickMember(roomId: string, userId: string, reason: string, key: string): Promise<Empty> {
  return request<Empty>(`${ROOM(roomId)}/members/${userId}/kick`, { method: 'POST', body: { reason }, idempotencyKey: key })
}

/** 一致性快照：教师首屏与断线恢复都从这里安装 throughSeq，再订阅事件。 */
export function readSnapshot(roomId: string, signal?: AbortSignal): Promise<Snapshot> {
  return request<Snapshot>(`${ROOM(roomId)}/snapshot`, { signal })
}

/* 知识点与题库：知识点由 G 提供，题目由 B 提供。 */

export function listKnowledgePoints(): Promise<KnowledgePointList> {
  return request<KnowledgePointList>('/knowledge-points')
}

export function createKnowledgePoint(body: KnowledgePointInput, key: string): Promise<KnowledgePoint> {
  return request<KnowledgePoint>('/knowledge-points', { method: 'POST', body, idempotencyKey: key })
}

export function listQuestions(params: QuestionQuery = {}): Promise<QuestionPage> {
  return request<QuestionPage>(
    `/questions${query({ cursor: params.cursor, limit: params.limit ?? 20, knowledgePointId: params.knowledgePointId, archived: params.archived })}`,
  )
}

export function createQuestion(body: QuestionWrite, key: string): Promise<Question> {
  return request<Question>('/questions', { method: 'POST', body, idempotencyKey: key })
}

export function getQuestion(questionId: string, version?: number): Promise<Question> {
  return request<Question>(`${QUESTION(questionId)}${query({ version })}`)
}

export function updateQuestion(questionId: string, body: QuestionUpdate, key: string): Promise<Question> {
  return request<Question>(QUESTION(questionId), { method: 'PUT', body, idempotencyKey: key })
}

export function archiveQuestion(questionId: string, expectedVersion: number, key: string): Promise<Question> {
  return request<Question>(`${QUESTION(questionId)}/archive`, { method: 'POST', body: { expectedVersion }, idempotencyKey: key })
}

/* 轮次、作答与统计：B 提供。开题后的截止以服务端时间判定。 */

export function listRounds(roomId: string, params: PageQuery = {}): Promise<RoundPage> {
  return request<RoundPage>(`${ROOM(roomId)}/rounds${query({ cursor: params.cursor, limit: params.limit ?? 20 })}`)
}

export function createRound(roomId: string, body: RoundCreate, key: string): Promise<Round> {
  return request<Round>(`${ROOM(roomId)}/rounds`, { method: 'POST', body, idempotencyKey: key })
}

export function getRound(roomId: string, roundId: string): Promise<Round> {
  return request<Round>(ROUND(roomId, roundId))
}

export function openRound(roomId: string, roundId: string, expectedVersion: number, key: string): Promise<Round> {
  return request<Round>(`${ROUND(roomId, roundId)}/open`, { method: 'POST', body: { expectedVersion }, idempotencyKey: key })
}

export function closeRound(roomId: string, roundId: string, expectedVersion: number, key: string): Promise<Round> {
  return request<Round>(`${ROUND(roomId, roundId)}/close`, { method: 'POST', body: { expectedVersion }, idempotencyKey: key })
}

export function revealRound(roomId: string, roundId: string, expectedVersion: number, key: string): Promise<Round> {
  return request<Round>(`${ROUND(roomId, roundId)}/reveal`, { method: 'POST', body: { expectedVersion }, idempotencyKey: key })
}

/** minSeq 要求统计至少覆盖某个事件序号，缓存不足时后端从数据库重算。 */
export function readStatistics(roomId: string, roundId: string, minSeq?: string): Promise<Statistics> {
  return request<Statistics>(`${ROUND(roomId, roundId)}/statistics${query({ minSeq })}`)
}

export function listRoundAnswers(roomId: string, roundId: string, params: PageQuery = {}): Promise<AnswerPage> {
  return request<AnswerPage>(`${ROUND(roomId, roundId)}/answers${query({ cursor: params.cursor, limit: params.limit ?? 20 })}`)
}

/* 举手与连麦：D 提供。 */

export function listHands(roomId: string): Promise<HandList> {
  return request<HandList>(HAND(roomId))
}

export function createCall(roomId: string, body: CallCreate, key: string): Promise<Call> {
  return request<Call>(`${ROOM(roomId)}/calls`, { method: 'POST', body, idempotencyKey: key })
}

export function readCurrentCall(roomId: string): Promise<Call | null> {
  return request<{ call: Call | null }>(`${ROOM(roomId)}/calls/current`).then(value => value.call)
}

export function updateCall(roomId: string, callId: string, body: CallAction, key: string): Promise<Call> {
  return request<Call>(CALL(roomId, callId), { method: 'PATCH', body, idempotencyKey: key })
}

export function readRtcConfig(roomId: string, callId: string): Promise<RtcConfig> {
  return request<RtcConfig>(`${CALL(roomId, callId)}/rtc-config`)
}

export function sendCallMessage(roomId: string, callId: string, text: string, key: string): Promise<TextMessage> {
  return request<TextMessage>(`${CALL(roomId, callId)}/messages`, { method: 'POST', body: { text }, idempotencyKey: key })
}

/* 事件、回放、诊断与看板：C/G/H 提供。 */

export type EventQuery = { afterSeq: string; untilSeq?: string; limit?: number }

export function readEvents(roomId: string, params: EventQuery): Promise<EventPage> {
  return request<EventPage>(
    `${ROOM(roomId)}/events${query({ afterSeq: params.afterSeq, untilSeq: params.untilSeq, limit: params.limit ?? 200 })}`,
  )
}

export function openReplay(roomId: string): Promise<ReplayManifest> {
  return request<ReplayManifest>(`${ROOM(roomId)}/replay`)
}

export function readReplaySnapshot(roomId: string, atSeq: string): Promise<ReplaySnapshot> {
  return request<ReplaySnapshot>(`${ROOM(roomId)}/replay/snapshot${query({ atSeq })}`)
}

export function readDiagnostics(roomId: string): Promise<Diagnostics> {
  return request<Diagnostics>(`${ROOM(roomId)}/diagnostics`)
}

export function readComparison(roomId: string, roundId: string): Promise<RetestComparison> {
  return request<RetestComparison>(`${ROUND(roomId, roundId)}/comparison`)
}

export function readObservability(roomId: string): Promise<Observability> {
  return request<Observability>(`${ROOM(roomId)}/observability`)
}

export function reportTelemetry(roomId: string, body: TelemetryInput, key: string): Promise<Empty> {
  return request<Empty>(`${ROOM(roomId)}/telemetry`, { method: 'POST', body, idempotencyKey: key })
}

/**
 * 教师端使用的全部路由，按接口文档的模板格式列出，供契约测试对照 OpenAPI。
 * 修改路径或方法时必须同时更新这里，测试会阻止与契约不一致的改动。
 */
export const CONTRACT_ENDPOINTS: ReadonlyArray<{ method: string; path: string }> = [
  { method: 'GET', path: '/rooms' },
  { method: 'POST', path: '/rooms' },
  { method: 'GET', path: ROOM() },
  { method: 'PATCH', path: ROOM() },
  { method: 'POST', path: `${ROOM()}/start` },
  { method: 'POST', path: `${ROOM()}/end` },
  { method: 'GET', path: `${ROOM()}/members` },
  { method: 'POST', path: `${ROOM()}/members/{userId}/kick` },
  { method: 'GET', path: `${ROOM()}/snapshot` },
  { method: 'GET', path: '/knowledge-points' },
  { method: 'POST', path: '/knowledge-points' },
  { method: 'GET', path: '/questions' },
  { method: 'POST', path: '/questions' },
  { method: 'GET', path: QUESTION() },
  { method: 'PUT', path: QUESTION() },
  { method: 'POST', path: `${QUESTION()}/archive` },
  { method: 'GET', path: `${ROOM()}/rounds` },
  { method: 'POST', path: `${ROOM()}/rounds` },
  { method: 'GET', path: ROUND() },
  { method: 'POST', path: `${ROUND()}/open` },
  { method: 'POST', path: `${ROUND()}/close` },
  { method: 'POST', path: `${ROUND()}/reveal` },
  { method: 'GET', path: `${ROUND()}/answers` },
  { method: 'GET', path: `${ROUND()}/statistics` },
  { method: 'GET', path: HAND() },
  { method: 'POST', path: `${ROOM()}/calls` },
  { method: 'GET', path: `${ROOM()}/calls/current` },
  { method: 'PATCH', path: CALL() },
  { method: 'GET', path: `${CALL()}/rtc-config` },
  { method: 'POST', path: `${CALL()}/messages` },
  { method: 'GET', path: `${ROOM()}/events` },
  { method: 'GET', path: `${ROOM()}/replay` },
  { method: 'GET', path: `${ROOM()}/replay/snapshot` },
  { method: 'GET', path: `${ROOM()}/diagnostics` },
  { method: 'GET', path: `${ROUND()}/comparison` },
  { method: 'GET', path: `${ROOM()}/observability` },
  { method: 'POST', path: `${ROOM()}/telemetry` },
]
