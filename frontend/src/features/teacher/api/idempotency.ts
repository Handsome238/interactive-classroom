import { currentUser } from '../../../shared/session'
import { newOperationKey } from '../../../shared/api/client'

/**
 * 一次逻辑操作的幂等键。键保存在 sessionStorage，页面刷新或请求超时后
 * 用同一内容重新发起仍会取得同一个键，从而得到原业务结果而不是第二条记录。
 */
export type OperationKey = {
  /** 逻辑操作名，例如 create-room、close-round */
  readonly scope: string
  readonly key: string
  readonly fingerprint: string
}

type StoredOperation = { key: string; fingerprint: string }

const PREFIX = 'classroom:teacher:op:'
const memory = new Map<string, StoredOperation>()

function storage(): Storage | null {
  try {
    return typeof sessionStorage === 'undefined' ? null : sessionStorage
  } catch {
    return null
  }
}

function readRaw(name: string): string | null {
  const box = storage()
  if (box) {
    try {
      const value = box.getItem(PREFIX + name)
      if (value !== null) return value
    } catch {
      // 读取失败时继续尝试内存回退
    }
  }
  const stored = memory.get(name)
  return stored ? JSON.stringify(stored) : null
}

function writeRaw(name: string, value: string): void {
  const box = storage()
  if (box) {
    try {
      box.setItem(PREFIX + name, value)
      return
    } catch {
      // 隐私模式或配额受限时退回内存，键在一次会话内仍然稳定
    }
  }
  memory.set(name, JSON.parse(value) as StoredOperation)
}

function removeRaw(name: string): void {
  const box = storage()
  if (box) {
    try {
      box.removeItem(PREFIX + name)
    } catch {
      // 忽略移除失败，下一次 beginOperation 会按指纹覆盖
    }
  }
  memory.delete(name)
}

function parseStored(raw: string | null): StoredOperation | null {
  if (!raw) return null
  try {
    const parsed: unknown = JSON.parse(raw)
    if (!parsed || typeof parsed !== 'object') return null
    const { key, fingerprint } = parsed as Partial<StoredOperation>
    return typeof key === 'string' && typeof fingerprint === 'string' ? { key, fingerprint } : null
  } catch {
    return null
  }
}

/** 稳定序列化：对象键排序、数组保序；用于判断请求内容是否变化。 */
export function canonicalize(value: unknown): string {
  if (value === undefined) return 'null'
  if (value === null || typeof value !== 'object') return JSON.stringify(value) ?? 'null'
  if (Array.isArray(value)) return `[${value.map(canonicalize).join(',')}]`
  const record = value as Record<string, unknown>
  const entries = Object.keys(record)
    .filter(name => record[name] !== undefined)
    .sort()
    .map(name => `${JSON.stringify(name)}:${canonicalize(record[name])}`)
  return `{${entries.join(',')}}`
}

/**
 * 取得本次逻辑操作的键：内容与上次未完成的操作相同则复用，否则生成新键。
 * 遇到 401/403 或教师修改了表单内容时必须调用新的 beginOperation。
 */
export function beginOperation(scope: string, body: unknown): OperationKey {
  scope = (currentUser.value?.userId ?? 'anonymous') + ':' + scope
  const fingerprint = canonicalize(body)
  const stored = parseStored(readRaw(scope))
  if (stored && stored.fingerprint === fingerprint) return { scope, key: stored.key, fingerprint }
  const key = newOperationKey()
  writeRaw(scope, JSON.stringify({ key, fingerprint } satisfies StoredOperation))
  return { scope, key, fingerprint }
}

/** 仅在业务成功（含幂等重放）后调用，让下一次操作取得新键。 */
export function completeOperation(operation: OperationKey): void {
  const stored = parseStored(readRaw(operation.scope))
  if (stored && stored.key === operation.key) removeRaw(operation.scope)
}
