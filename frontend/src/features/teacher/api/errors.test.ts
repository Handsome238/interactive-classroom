import { expect, it } from 'vitest'
import { ApiFailure } from '../../../shared/api/client'
import { isSessionFailure, isVersionConflict, retryPolicy, teacherFailureMessage, teacherFailureText } from './errors'

it('已定义错误码使用教师端文案', () => {
  expect(teacherFailureMessage(new ApiFailure(409, 'ROOM_ENDED', '课堂已经结束'))).toBe('课堂已经结束')
  expect(teacherFailureMessage(new ApiFailure(409, 'ROUND_ALREADY_OPEN', 'x'))).toBe('已有进行中的轮次，请先截止当前轮次')
  expect(teacherFailureMessage(new ApiFailure(429, 'RATE_LIMITED', 'x'))).toBe('操作过于频繁，请稍后再试')
})

it('未定义错误码按 HTTP 状态回退', () => {
  expect(teacherFailureMessage(new ApiFailure(500, 'UNEXPECTED', '内部错误'))).toBe('服务器暂时无法完成请求，请稍后重试')
  expect(teacherFailureMessage(new ApiFailure(403, 'UNEXPECTED', '禁止'))).toBe('没有执行该操作所需的权限')
  expect(teacherFailureMessage(new ApiFailure(400, 'UNEXPECTED', '字段不合法'))).toBe('字段不合法')
  expect(teacherFailureMessage(new Error('网络中断'))).toBe('网络中断')
})

it('提示文案附带请求编号', () => {
  expect(teacherFailureText(new ApiFailure(409, 'ROOM_ENDED', 'x', 'req-1'))).toBe('课堂已经结束（请求编号 req-1）')
  expect(teacherFailureText(new ApiFailure(409, 'ROOM_ENDED', 'x'))).toBe('课堂已经结束')
})

it('只有 VERSION_CONFLICT 视为版本冲突', () => {
  expect(isVersionConflict(new ApiFailure(409, 'VERSION_CONFLICT', 'x'))).toBe(true)
  expect(isVersionConflict(new ApiFailure(409, 'ROUND_STATE_INVALID', 'x'))).toBe(false)
  expect(isVersionConflict(new Error('x'))).toBe(false)
})

it('401 归为会话失效', () => {
  expect(isSessionFailure(new ApiFailure(401, 'AUTH_REQUIRED', 'x'))).toBe(true)
  expect(isSessionFailure(new ApiFailure(403, 'FORBIDDEN', 'x'))).toBe(false)
})

it('重试策略区分保留原键、限流与结果未知', () => {
  expect(retryPolicy(new ApiFailure(502, 'GATEWAY_ERROR', 'x'))).toBe('same-key')
  expect(retryPolicy(new ApiFailure(503, 'DEPENDENCY_UNAVAILABLE', 'x'))).toBe('same-key')
  expect(retryPolicy(new ApiFailure(504, 'GATEWAY_ERROR', 'x'))).toBe('same-key')
  expect(retryPolicy(new ApiFailure(429, 'RATE_LIMITED', 'x'))).toBe('after-delay')
  expect(retryPolicy(new ApiFailure(409, 'VERSION_CONFLICT', 'x'))).toBe('reload')
  expect(retryPolicy(new ApiFailure(409, 'ROUND_CLOSED', 'x'))).toBe('none')
  expect(retryPolicy(new ApiFailure(500, 'INTERNAL_ERROR', 'x'))).toBe('query-first')
  expect(retryPolicy(new ApiFailure(401, 'AUTH_REQUIRED', 'x'))).toBe('reauthenticate')
  expect(retryPolicy(new Error('x'))).toBe('none')
})
