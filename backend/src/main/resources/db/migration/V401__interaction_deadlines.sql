CREATE INDEX ix_call_deadlines ON voice_call (state, expires_at, call_id);
