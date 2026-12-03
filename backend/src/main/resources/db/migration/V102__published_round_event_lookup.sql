-- 当前恢复快照按发布事件的提交序号定位最新轮次，避免毫秒时间相同或回拨时选错题目。
CREATE INDEX ix_room_event_type_sequence ON room_event(room_id,event_type,room_seq);
