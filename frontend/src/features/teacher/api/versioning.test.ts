import { expect, it, vi } from 'vitest'
import { ApiFailure } from '../../../shared/api/client'
import { runVersionedWrite } from './versioning'

it('成功时直接返回业务结果，不重读对象', async () => {
  const reload = vi.fn()
  const outcome = await runVersionedWrite(async () => 'room-v2', reload)
  expect(outcome).toEqual({ status: 'ok', value: 'room-v2' })
  expect(reload).not.toHaveBeenCalled()
})

it('版本冲突时重读一次并交回页面，由教师确认后重新发起', async () => {
  const reload = vi.fn().mockResolvedValue(undefined)
  const write = vi.fn().mockRejectedValue(new ApiFailure(409, 'VERSION_CONFLICT', '版本落后'))
  const outcome = await runVersionedWrite(write, reload)
  expect(outcome.status).toBe('stale')
  expect(reload).toHaveBeenCalledTimes(1)
  expect(write).toHaveBeenCalledTimes(1)
})

it('其他业务冲突继续抛出，由页面处理', async () => {
  await expect(
    runVersionedWrite(async () => {
      throw new ApiFailure(409, 'ROUND_STATE_INVALID', '状态不允许')
    }, vi.fn()),
  ).rejects.toBeInstanceOf(ApiFailure)
})
