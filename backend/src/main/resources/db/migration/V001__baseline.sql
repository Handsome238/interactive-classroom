-- A 维护基线；使用过的迁移不修改。业务时间统一 UTC；同一课堂事务先锁 classroom_writer。
CREATE TABLE app_user (
  user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  username VARCHAR(64) NOT NULL UNIQUE,
  display_name VARCHAR(50) NOT NULL,
  role VARCHAR(16) NOT NULL,
  password_hash VARCHAR(100) NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT chk_user_role CHECK (role IN ('TEACHER','STUDENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Spring Session JDBC；会话内容只有身份和 CSRF 等基础数据，不存题库或课堂状态。
CREATE TABLE SPRING_SESSION (
  PRIMARY_ID CHAR(36) NOT NULL PRIMARY KEY,
  SESSION_ID CHAR(36) NOT NULL,
  CREATION_TIME BIGINT NOT NULL,
  LAST_ACCESS_TIME BIGINT NOT NULL,
  MAX_INACTIVE_INTERVAL INT NOT NULL,
  EXPIRY_TIME BIGINT NOT NULL,
  PRINCIPAL_NAME VARCHAR(100),
  UNIQUE KEY SPRING_SESSION_IX1 (SESSION_ID),
  KEY SPRING_SESSION_IX2 (EXPIRY_TIME),
  KEY SPRING_SESSION_IX3 (PRINCIPAL_NAME)
) ENGINE=InnoDB;
CREATE TABLE SPRING_SESSION_ATTRIBUTES (
  SESSION_PRIMARY_ID CHAR(36) NOT NULL,
  ATTRIBUTE_NAME VARCHAR(200) NOT NULL,
  ATTRIBUTE_BYTES BLOB NOT NULL,
  PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
  CONSTRAINT SPRING_SESSION_ATTRIBUTES_FK FOREIGN KEY (SESSION_PRIMARY_ID) REFERENCES SPRING_SESSION(PRIMARY_ID) ON DELETE CASCADE
) ENGINE=InnoDB;

CREATE TABLE classroom (
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  title VARCHAR(100) NOT NULL,
  join_code CHAR(6) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'CREATED',
  version INT NOT NULL DEFAULT 1,
  capacity INT NOT NULL,
  active_join_code CHAR(6) GENERATED ALWAYS AS (CASE WHEN state<>'ENDED' THEN join_code ELSE NULL END) STORED,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  ended_at TIMESTAMP(3) NULL,
  UNIQUE KEY uq_active_join_code (active_join_code),
  KEY ix_room_owner (owner_id,created_at,room_id),
  FOREIGN KEY (owner_id) REFERENCES app_user(user_id),
  CHECK (state IN ('CREATED','RUNNING','ENDED')),
  CHECK (capacity BETWEEN 1 AND 200), CHECK (version>=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE classroom_writer (
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  last_seq BIGINT NOT NULL DEFAULT 0,
  FOREIGN KEY (room_id) REFERENCES classroom(room_id), CHECK (last_seq>=0)
) ENGINE=InnoDB;
CREATE TABLE membership (
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'JOINED',
  joined_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (room_id,user_id), KEY ix_member_user (user_id,room_id),
  FOREIGN KEY (room_id) REFERENCES classroom(room_id), FOREIGN KEY (user_id) REFERENCES app_user(user_id),
  CHECK (state IN ('JOINED','LEFT','KICKED'))
) ENGINE=InnoDB;

CREATE TABLE knowledge_point (
  knowledge_point_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  name VARCHAR(80) NOT NULL, description VARCHAR(500) NOT NULL DEFAULT '',
  UNIQUE KEY uq_knowledge_name (owner_id,name), FOREIGN KEY (owner_id) REFERENCES app_user(user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE question (
  question_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  owner_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  latest_version INT NOT NULL, archived BOOLEAN NOT NULL DEFAULT FALSE,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY ix_question_owner (owner_id,created_at,question_id), FOREIGN KEY (owner_id) REFERENCES app_user(user_id)
) ENGINE=InnoDB;
CREATE TABLE question_version (
  question_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  version INT NOT NULL,
  knowledge_point_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  question_type VARCHAR(16) NOT NULL,
  stem TEXT NOT NULL, options_json JSON NOT NULL, correct_option_ids JSON NOT NULL, explanation TEXT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (question_id,version),
  FOREIGN KEY (question_id) REFERENCES question(question_id),
  FOREIGN KEY (knowledge_point_id) REFERENCES knowledge_point(knowledge_point_id),
  CHECK (question_type IN ('SINGLE','MULTIPLE','TRUE_FALSE')), CHECK (version>=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE question_round (
  round_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  question_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  question_version INT NOT NULL, state VARCHAR(16) NOT NULL DEFAULT 'DRAFT', version INT NOT NULL DEFAULT 1,
  duration_seconds INT NOT NULL, shuffle_options BOOLEAN NOT NULL,
  source_round_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  eligible_count INT NOT NULL DEFAULT 0,
  opened_at TIMESTAMP(3) NULL, deadline_at TIMESTAMP(3) NULL, closed_at TIMESTAMP(3) NULL,
  revealed_at TIMESTAMP(3) NULL, created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  open_room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (CASE WHEN state='OPEN' THEN room_id ELSE NULL END) STORED,
  UNIQUE KEY uq_round_room (room_id,round_id), UNIQUE KEY uq_one_open_round (open_room_id),
  KEY ix_round_room (room_id,created_at,round_id),
  FOREIGN KEY (room_id) REFERENCES classroom(room_id), FOREIGN KEY (question_id,question_version) REFERENCES question_version(question_id,version),
  FOREIGN KEY (source_round_id) REFERENCES question_round(round_id),
  CHECK (state IN ('DRAFT','OPEN','CLOSED','REVEALED')),
  CHECK (duration_seconds BETWEEN 10 AND 1800), CHECK (eligible_count BETWEEN 0 AND 200)
) ENGINE=InnoDB;
CREATE TABLE round_eligibility (
  round_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  option_order JSON NOT NULL,
  PRIMARY KEY (round_id,user_id), FOREIGN KEY (round_id) REFERENCES question_round(round_id), FOREIGN KEY (user_id) REFERENCES app_user(user_id)
) ENGINE=InnoDB;
CREATE TABLE answer (
  answer_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  selected_option_ids JSON NOT NULL, is_correct BOOLEAN NOT NULL,
  accepted_at TIMESTAMP(3) NOT NULL, room_seq BIGINT NOT NULL,
  UNIQUE KEY uq_answer_once (room_id,round_id,user_id), KEY ix_answer_page (round_id,accepted_at,answer_id),
  FOREIGN KEY (room_id,round_id) REFERENCES question_round(room_id,round_id), FOREIGN KEY (round_id,user_id) REFERENCES round_eligibility(round_id,user_id)
) ENGINE=InnoDB;

CREATE TABLE idempotency_record (
  user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  http_method VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  resource_path VARCHAR(384) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  idempotency_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  response_json JSON NULL, expires_at TIMESTAMP(3) NOT NULL,
  PRIMARY KEY (user_id,http_method,resource_path,idempotency_key), KEY ix_idempotency_expiry (expires_at)
) ENGINE=InnoDB;
CREATE TABLE room_event (
  event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  room_seq BIGINT NOT NULL, event_type VARCHAR(32) NOT NULL, payload JSON NOT NULL,
  schema_version INT NOT NULL DEFAULT 1, occurred_at TIMESTAMP(3) NOT NULL,
  trace_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  UNIQUE KEY uq_room_sequence (room_id,room_seq), FOREIGN KEY (room_id) REFERENCES classroom(room_id), CHECK (room_seq>0)
) ENGINE=InnoDB;
CREATE TABLE outbox (
  event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING', attempts INT NOT NULL DEFAULT 0,
  lease_owner VARCHAR(64) NULL, lease_until TIMESTAMP(3) NULL,
  next_attempt_at TIMESTAMP(3) NOT NULL, published_at TIMESTAMP(3) NULL,
  last_error_code VARCHAR(64) NULL,
  KEY ix_outbox_claim (status,next_attempt_at,lease_until), FOREIGN KEY (event_id) REFERENCES room_event(event_id),
  CHECK (status IN ('PENDING','CLAIMED','PUBLISHED'))
) ENGINE=InnoDB;
CREATE TABLE hand_raise (
  hand_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  state VARCHAR(16) NOT NULL, queue_seq BIGINT NOT NULL, raised_at TIMESTAMP(3) NOT NULL,
  waiting_user_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (CASE WHEN state='WAITING' THEN user_id ELSE NULL END) STORED,
  UNIQUE KEY uq_waiting_hand (room_id,waiting_user_id), KEY ix_hand_queue (room_id,state,queue_seq),
  FOREIGN KEY (room_id,user_id) REFERENCES membership(room_id,user_id), CHECK (state IN ('WAITING','SELECTED','DONE','CANCELLED'))
) ENGINE=InnoDB;
CREATE TABLE voice_call (
  call_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  teacher_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  student_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  hand_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  state VARCHAR(16) NOT NULL, media_mode VARCHAR(8) NOT NULL DEFAULT 'AUDIO', version INT NOT NULL DEFAULT 1,
  expires_at TIMESTAMP(3) NOT NULL, teacher_connected BOOLEAN NOT NULL DEFAULT FALSE, student_connected BOOLEAN NOT NULL DEFAULT FALSE,
  active_room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (CASE WHEN state IN ('INVITED','CONNECTING','ACTIVE') THEN room_id ELSE NULL END) STORED,
  UNIQUE KEY uq_one_active_call (active_room_id), KEY ix_call_room (room_id,state),
  FOREIGN KEY (room_id,student_id) REFERENCES membership(room_id,user_id), FOREIGN KEY (teacher_id) REFERENCES app_user(user_id), FOREIGN KEY (hand_id) REFERENCES hand_raise(hand_id),
  CHECK (state IN ('INVITED','CONNECTING','ACTIVE','ENDED','DECLINED','EXPIRED')), CHECK (media_mode IN ('AUDIO','TEXT'))
) ENGINE=InnoDB;
CREATE TABLE call_message (
  message_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  call_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  sender_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  text VARCHAR(1000) NOT NULL, sent_at TIMESTAMP(3) NOT NULL, room_seq BIGINT NOT NULL,
  KEY ix_call_messages (call_id,room_seq), FOREIGN KEY (call_id) REFERENCES voice_call(call_id), FOREIGN KEY (sender_id) REFERENCES app_user(user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE room_snapshot (
  room_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  through_seq BIGINT NOT NULL, state_json JSON NOT NULL, schema_version INT NOT NULL DEFAULT 1,
  generated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (room_id,through_seq), FOREIGN KEY (room_id) REFERENCES classroom(room_id), CHECK (through_seq>=0)
) ENGINE=InnoDB;
