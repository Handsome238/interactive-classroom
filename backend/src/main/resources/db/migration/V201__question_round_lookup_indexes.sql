-- B 维护：题库/轮次查询索引。只依赖 V001 基线，可乱序执行；索引均为新增，不改表结构。
-- question 列表按 owner + archived 过滤并按 created_at 倒序翻页；基线 ix_question_owner 不含 archived。
CREATE INDEX ix_question_owner_archived ON question (owner_id, archived, created_at, question_id);

-- 自动截止任务扫描到期 OPEN 轮次；基线索引以 room_id 为前缀，无法直接按状态+截止时间定位。
CREATE INDEX ix_round_deadline ON question_round (state, deadline_at);
