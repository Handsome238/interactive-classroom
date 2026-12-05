import { ApiFailure } from '../../../shared/api/client'
import { isVersionConflict } from './errors'

export type VersionedOutcome<T> = { status: 'ok'; value: T } | { status: 'stale'; error: ApiFailure }

/**
 * 版本化写操作：请求携带教师最近读取到的 expectedVersion。
 * 成功后直接返回；出现 VERSION_CONFLICT 时重读对象并交回页面，
 * 由教师核对最新状态后确认，不自动重试，也不把版本号加一。
 */
export async function runVersionedWrite<T>(write: () => Promise<T>, reload: () => Promise<unknown>): Promise<VersionedOutcome<T>> {
  try {
    return { status: 'ok', value: await write() }
  } catch (error) {
    if (!(error instanceof ApiFailure) || !isVersionConflict(error)) throw error
    await reload()
    return { status: 'stale', error }
  }
}
