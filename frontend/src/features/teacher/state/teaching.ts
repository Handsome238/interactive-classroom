import { beginOperation, completeOperation } from '../api/idempotency'
import { isVersionConflict } from '../api/errors'
import type { Question, Round, Statistics } from '../api/requests'

export async function write<T>(scope: string, body: unknown, send: (key: string) => Promise<T>) {
  const op = beginOperation(scope, body)
  try {
    const result = await send(op.key)
    completeOperation(op)
    return result
  } catch (e) {
    if (isVersionConflict(e)) completeOperation(op)
    throw e
  }
}

export async function collectPages<T>(fetchPage: (cursor?: string) => Promise<{items:T[], nextCursor:string|null}>) {
  const rows:T[] = []
  const seen = new Set<string>()
  let cursor: string | undefined
  do {
    const page = await fetchPage(cursor)
    rows.push(...page.items)
    cursor = page.nextCursor ?? undefined
    if (cursor && seen.has(cursor)) throw new Error('重复的分页游标')
    if (cursor) seen.add(cursor)
  } while (cursor)
  return rows
}

export function canRetest(source: Round, next: Question, rounds: Round[]) {
  return source.state === 'REVEALED' && next.question.knowledgePointId === source.knowledgePointId &&
    !next.archived && source.questionId !== next.questionId && !rounds.some(r => r.questionId === next.questionId)
}

export function percent(value: number | null) {
  return value == null ? '—' : Number((value * 100).toFixed(2)) + '%'
}

export function newer(current: Statistics | undefined, next: Statistics) {
  if (!current) return true
  if (current.roundId !== next.roundId) return false
  const delta = BigInt(next.throughSeq) - BigInt(current.throughSeq)
  return delta > 0n || (delta === 0n && Date.parse(next.generatedAt) > Date.parse(current.generatedAt))
}
