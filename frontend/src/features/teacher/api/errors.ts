import { ApiFailure } from '../../../shared/api/client'

/** 失败后的处理建议；页面据此决定提示与下一步按钮。 */
export type FailureRetry =
  | 'same-key' // 网络或依赖暂时故障：保留原幂等键重试
  | 'after-delay' // 限流：遵守 Retry-After 秒数后用原键重试
  | 'query-first' // 结果未知：先查询再决定，不自动重试
  | 'reload' // 状态版本落后：重读对象，由教师确认后重新发起
  | 'reauthenticate'
  | 'none'

/** 教师端会遇到的稳定错误码；文案只用于提示，页面分支必须判断 code。 */
const MESSAGES: Record<string, string> = {
  AUTH_REQUIRED: '登录状态已失效，请重新登录',
  AUTH_FAILED: '账号或密码不正确',
  FORBIDDEN: '没有该课堂或题库的操作权限',
  CSRF_INVALID: '请求校验已过期，请重新发起本次操作',
  ORIGIN_REJECTED: '访问来源不被允许，请检查访问地址',
  NOT_FOUND: '资源不存在或已被移除',
  ROOM_NOT_FOUND: '加入码无效，请核对后重新输入',
  MEMBER_NOT_FOUND: '该学生不是本课堂的有效成员',
  QUESTION_VERSION_NOT_FOUND: '题目版本不可用，请重新选择',
  VERSION_CONFLICT: '课堂状态已被其他操作更新，请核对最新状态后再确认',
  IDEMPOTENCY_CONFLICT: '相同的请求标识已用于不同内容，请重新发起本次操作',
  ANSWER_ALREADY_SUBMITTED: '本轮已有其他正式答案',
  ROOM_FULL: '课堂人数已达到容量上限',
  ROOM_ENDED: '课堂已经结束',
  ROOM_STATE_INVALID: '当前课堂状态不允许此操作',
  ROUND_ALREADY_OPEN: '已有进行中的轮次，请先截止当前轮次',
  ROUND_STATE_INVALID: '当前轮次状态不允许此操作',
  ROUND_CLOSED: '本轮已截止',
  KNOWLEDGE_DUPLICATE: '已存在同名知识点',
  CALL_BUSY: '已有进行中的连麦或文字互动',
  CALL_STATE_INVALID: '通话状态已经变化，请刷新当前通话',
  CALL_FORBIDDEN: '只有通话双方可以操作该通话',
  CURSOR_AHEAD: '课堂数据尚未提交到该序号，请重新读取快照',
  CURSOR_EXPIRED: '事件已超出保留窗口，请重新读取课堂快照',
  OPTION_INVALID: '选项内容不符合题目要求',
  RETEST_INVALID: '二次测验的原轮次、知识点或题目不符合要求',
  NOT_ELIGIBLE: '当前账号不在本轮作答名单中',
  MEMBER_KICKED: '该账号已被移出课堂',
  PAYLOAD_TOO_LARGE: '请求内容超过大小限制',
  RATE_LIMITED: '操作过于频繁，请稍后再试',
  DEPENDENCY_UNAVAILABLE: '存储服务暂时不可用，本次操作未成功',
  INTERNAL_ERROR: '服务器处理失败，请稍后重试',
}

export function teacherFailureMessage(error: unknown): string {
  if (error instanceof ApiFailure) {
    const known = MESSAGES[error.code]
    if (known) return known
    if (error.status === 401) return '登录状态已失效，请重新登录'
    if (error.status === 403) return '没有执行该操作所需的权限'
    if (error.status >= 500) return '服务器暂时无法完成请求，请稍后重试'
    return error.message || `请求失败（HTTP ${error.status}）`
  }
  return error instanceof Error && error.message ? error.message : '请求失败，请重试'
}

/** 提示文案附带 requestId，便于用后端日志定位。 */
export function teacherFailureText(error: unknown): string {
  const message = teacherFailureMessage(error)
  const requestId = error instanceof ApiFailure ? error.requestId : undefined
  return requestId ? `${message}（请求编号 ${requestId}）` : message
}

export function isVersionConflict(error: unknown): boolean {
  return error instanceof ApiFailure && error.code === 'VERSION_CONFLICT'
}

export function isSessionFailure(error: unknown): boolean {
  return error instanceof ApiFailure && (error.status === 401 || error.code === 'AUTH_REQUIRED')
}

/**
 * client.ts 目前不透出 retryable 字段，因此只按状态码与错误码归类：
 * 只有 502/503/504、DEPENDENCY_UNAVAILABLE、429 属于可重试；
 * 500 结果不确定，必须先查询，不自动重试。
 */
export function retryPolicy(error: unknown): FailureRetry {
  if (!(error instanceof ApiFailure)) return 'none'
  if (error.status === 429 || error.code === 'RATE_LIMITED') return 'after-delay'
  if (error.status === 502 || error.status === 503 || error.status === 504 || error.code === 'DEPENDENCY_UNAVAILABLE') return 'same-key'
  if (error.code === 'VERSION_CONFLICT') return 'reload'
  if (error.status === 401) return 'reauthenticate'
  if (error.status === 500) return 'query-first'
  return 'none'
}
