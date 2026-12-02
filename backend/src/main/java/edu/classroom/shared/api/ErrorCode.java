package edu.classroom.shared.api;
public enum ErrorCode {
    VALIDATION_FAILED(400, "参数类型、长度、枚举、集合约束不符合契约", false),
    AUTH_REQUIRED(401, "会话不存在或已过期", false),
    AUTH_FAILED(401, "账号或密码不匹配", false),
    FORBIDDEN(403, "不具有课堂、题库或对象权限", false),
    CSRF_INVALID(403, "缺失或无效的CSRF校验", false),
    ORIGIN_REJECTED(403, "HTTP或WebSocket来源不在同源白名单", false),
    NOT_FOUND(404, "资源不存在或应隐藏其存在性", false),
    ROOM_NOT_FOUND(404, "加入码无效", false),
    MEMBER_NOT_FOUND(404, "不是本课堂有效学生", false),
    QUESTION_VERSION_NOT_FOUND(404, "题目版本不可用", false),
    VERSION_CONFLICT(409, "expectedVersion落后", false),
    IDEMPOTENCY_CONFLICT(409, "同一幂等键用于不同规范化请求体", false),
    ANSWER_ALREADY_SUBMITTED(409, "本轮已有不同正式答案", false),
    ROOM_FULL(409, "有效学生人数已达到容量", false),
    ROOM_ENDED(409, "课堂已经结束", false),
    ROOM_STATE_INVALID(409, "课堂状态不允许此操作", false),
    ROUND_ALREADY_OPEN(409, "已有其他进行中的轮次", false),
    ROUND_STATE_INVALID(409, "轮次状态不允许转换", false),
    ROUND_CLOSED(409, "未曾成功提交且已达到截止时间或已截止", false),
    KNOWLEDGE_DUPLICATE(409, "同一教师存在同名知识点", false),
    CALL_BUSY(409, "已有活动通话", false),
    CALL_STATE_INVALID(409, "通话状态不匹配或已超时", false),
    CURSOR_AHEAD(409, "游标或minSeq超过当前已提交上界", false),
    CURSOR_EXPIRED(410, "游标早于保留事件窗口", false),
    OPTION_INVALID(422, "选项不属于冻结版本或数量错误", false),
    RETEST_INVALID(422, "原轮次、知识点、新题或公布状态不符合二次测验要求", false),
    NOT_ELIGIBLE(403, "不在本轮冻结名单或当前资格无效", false),
    MEMBER_KICKED(403, "已被教师移出课堂", false),
    CALL_FORBIDDEN(403, "不是通话双方", false),
    PAYLOAD_TOO_LARGE(413, "HTTP或WS消息超过限制", false),
    RATE_LIMITED(429, "超过接口限流", false),
    DEPENDENCY_UNAVAILABLE(503, "持久存储暂不可写，未返回成功", true),
    INTERNAL_ERROR(500, "未分类错误", true);
    private final int status; private final String message; private final boolean retryable;
    ErrorCode(int status, String message, boolean retryable) { this.status=status; this.message=message; this.retryable=retryable; }
    public int status() { return status; }
    public String message() { return message; }
    public boolean retryable() { return retryable; }
}
