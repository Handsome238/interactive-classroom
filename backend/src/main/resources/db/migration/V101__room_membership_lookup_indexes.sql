-- 加入码可能在历史课堂结束后复用；按创建时间稳定查找最近的历史课堂。
CREATE INDEX ix_room_join_history ON classroom(join_code,created_at,room_id);
-- 成员名单以首次加入时间和用户 ID 做稳定分页。
CREATE INDEX ix_membership_page ON membership(room_id,joined_at,user_id);
