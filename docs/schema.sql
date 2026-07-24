-- Runtime auth note:
-- Business services write user ownership from JWT CurrentUser.
-- Defaults like 'legacy-user' only keep old rows/schema migrations compatible;
-- they are not an auth fallback and should not be treated as a trusted runtime identity.

CREATE TABLE user_account (
  user_id VARCHAR(128) PRIMARY KEY,
  username VARCHAR(64) NOT NULL UNIQUE,
  password_hash VARCHAR(128) NOT NULL,
  display_name VARCHAR(128) NOT NULL,
  role VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  create_time TIMESTAMP NOT NULL,
  update_time TIMESTAMP NOT NULL
);

CREATE TABLE user_session (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  session_id VARCHAR(128) NOT NULL UNIQUE,
  user_id VARCHAR(128) NOT NULL,
  refresh_token_hash VARCHAR(128) NOT NULL UNIQUE,
  status VARCHAR(32) NOT NULL,
  expires_at TIMESTAMP NOT NULL,
  create_time TIMESTAMP NOT NULL,
  update_time TIMESTAMP NOT NULL,
  revoked_at TIMESTAMP,
  INDEX idx_user_session_user_id(user_id),
  INDEX idx_user_session_status(status)
);

CREATE TABLE chat_session (
  id VARCHAR(64) PRIMARY KEY,
  user_id VARCHAR(128),
  title VARCHAR(255) NOT NULL,
  summary TEXT,
  version BIGINT NOT NULL DEFAULT 0,
  next_message_sequence BIGINT NOT NULL DEFAULT 1,
  last_message_sequence BIGINT NOT NULL DEFAULT 0,
  summary_version BIGINT NOT NULL DEFAULT 0,
  summary_up_to_sequence BIGINT NOT NULL DEFAULT 0,
  summary_requested_up_to_sequence BIGINT NOT NULL DEFAULT 0,
  message_count BIGINT NOT NULL DEFAULT 0,
  hot_message_count BIGINT NOT NULL DEFAULT 0,
  archived_up_to_sequence BIGINT NOT NULL DEFAULT 0,
  last_activity_time DATETIME,
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL,
  INDEX idx_chat_session_user_update(user_id, update_time),
  INDEX idx_chat_session_update(update_time),
  INDEX idx_chat_session_archive(last_activity_time, id)
);

CREATE TABLE chat_message (
  id VARCHAR(64) PRIMARY KEY,
  session_id VARCHAR(64) NOT NULL,
  sequence_no BIGINT NOT NULL,
  client_message_id VARCHAR(128),
  reply_to_message_id VARCHAR(64),
  role VARCHAR(32) NOT NULL,
  content MEDIUMTEXT NOT NULL,
  token_count INT DEFAULT 0,
  summarized BOOLEAN DEFAULT FALSE,
  status VARCHAR(32) NOT NULL DEFAULT 'COMPLETED',
  content_revision BIGINT NOT NULL DEFAULT 0,
  metadata JSON,
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL,
  UNIQUE INDEX uk_chat_message_sequence(session_id, sequence_no),
  UNIQUE INDEX uk_chat_message_client(session_id, client_message_id),
  INDEX idx_chat_message_session(session_id, create_time),
  INDEX idx_chat_message_status(status, update_time),
  INDEX idx_chat_message_reply(reply_to_message_id)
);

CREATE TABLE chat_message_archive (
  id VARCHAR(64) PRIMARY KEY,
  session_id VARCHAR(64) NOT NULL,
  sequence_no BIGINT NOT NULL,
  client_message_id VARCHAR(128),
  reply_to_message_id VARCHAR(64),
  role VARCHAR(32) NOT NULL,
  content MEDIUMTEXT NOT NULL,
  token_count INT DEFAULT 0,
  summarized BOOLEAN DEFAULT FALSE,
  status VARCHAR(32) NOT NULL,
  content_revision BIGINT NOT NULL DEFAULT 0,
  metadata JSON,
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL,
  archived_at DATETIME NOT NULL,
  UNIQUE INDEX uk_chat_archive_sequence(session_id, sequence_no),
  INDEX idx_chat_archive_session(session_id, sequence_no),
  INDEX idx_chat_archive_client(session_id, client_message_id),
  INDEX idx_chat_archive_reply(reply_to_message_id)
);

CREATE TABLE rag_document (
  document_id VARCHAR(64) PRIMARY KEY,
  kb_id VARCHAR(64) NOT NULL DEFAULT 'default',
  name VARCHAR(255) NOT NULL,
  content_type VARCHAR(128),
  chunk_count INT DEFAULT 0,
  owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user',
  visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE',
  object_key VARCHAR(1024) NOT NULL DEFAULT '',
  sha256 CHAR(64) NOT NULL DEFAULT '',
  status VARCHAR(32) NOT NULL DEFAULT 'READY',
  active_generation_id VARCHAR(128) NOT NULL DEFAULT '',
  version BIGINT NOT NULL DEFAULT 0,
  last_job_id VARCHAR(64) NOT NULL DEFAULT '',
  create_time DATETIME NOT NULL,
  updated_time DATETIME,
  INDEX idx_rag_doc_owner(owner_user_id, create_time)
);

CREATE TABLE knowledge_chunk (
  id VARCHAR(64) PRIMARY KEY,
  logical_chunk_id VARCHAR(255) NOT NULL DEFAULT '',
  kb_id VARCHAR(64) NOT NULL,
  doc_id VARCHAR(64) NOT NULL,
  generation_id VARCHAR(128) NOT NULL DEFAULT 'legacy',
  chunk_level VARCHAR(16) NOT NULL DEFAULT 'CHILD',
  parent_chunk_id VARCHAR(255) NOT NULL DEFAULT '',
  chunk_index INT NOT NULL,
  title VARCHAR(255),
  section VARCHAR(255),
  page INT DEFAULT 0,
  page_end INT DEFAULT 0,
  block_start INT DEFAULT 0,
  block_end INT DEFAULT 0,
  source_anchor VARCHAR(1024) NOT NULL DEFAULT '',
  content MEDIUMTEXT NOT NULL,
  retrieval_text MEDIUMTEXT,
  summary TEXT,
  metadata JSON,
  vector_id VARCHAR(128),
  sparse_vector_id VARCHAR(128),
  token_count INT DEFAULT 0,
  source VARCHAR(512),
  tags JSON,
  parser_version VARCHAR(64) NOT NULL DEFAULT '',
  chunker_version VARCHAR(64) NOT NULL DEFAULT '',
  owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user',
  visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE',
  create_time DATETIME,
  INDEX idx_doc_id(doc_id),
  INDEX idx_kb_id(kb_id),
  INDEX idx_chunk_owner(owner_user_id, kb_id)
);

CREATE TABLE rag_document_generation (
  generation_id VARCHAR(128) PRIMARY KEY,
  document_id VARCHAR(64) NOT NULL,
  kb_id VARCHAR(64) NOT NULL,
  owner_user_id VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL,
  parser_version VARCHAR(64),
  chunker_version VARCHAR(64),
  chunk_count INT DEFAULT 0,
  error_message TEXT,
  vector_migrated_at DATETIME,
  created_at DATETIME NOT NULL,
  published_at DATETIME,
  retired_at DATETIME,
  INDEX idx_generation_document(document_id, status),
  INDEX idx_generation_cleanup(status, retired_at)
);

CREATE TABLE rag_ingest_job (
  job_id VARCHAR(64) PRIMARY KEY,
  document_id VARCHAR(64) NOT NULL,
  generation_id VARCHAR(128) NOT NULL,
  kb_id VARCHAR(64) NOT NULL,
  owner_user_id VARCHAR(128) NOT NULL,
  status VARCHAR(32) NOT NULL,
  stage VARCHAR(32),
  attempt INT NOT NULL DEFAULT 0,
  max_attempts INT NOT NULL DEFAULT 4,
  worker_id VARCHAR(128),
  error_message TEXT,
  retry_at DATETIME NOT NULL,
  heartbeat_at DATETIME,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  started_at DATETIME,
  completed_at DATETIME,
  INDEX idx_ingest_queue(status, retry_at),
  INDEX idx_ingest_owner(owner_user_id, created_at),
  INDEX idx_ingest_heartbeat(status, heartbeat_at)
);

CREATE TABLE rag_kb_version (
  owner_user_id VARCHAR(128) NOT NULL,
  kb_id VARCHAR(64) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY(owner_user_id, kb_id)
);

CREATE TABLE rag_vector_delete_tombstone (
  document_id VARCHAR(64) PRIMARY KEY,
  owner_user_id VARCHAR(128) NOT NULL,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  INDEX idx_vector_delete_updated(updated_at)
);

CREATE TABLE rag_generation_cleanup_tombstone (
  generation_id VARCHAR(128) PRIMARY KEY,
  job_id VARCHAR(64) NOT NULL,
  attempt INT NOT NULL,
  revision BIGINT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL,
  updated_at DATETIME NOT NULL,
  INDEX idx_generation_cleanup_updated(updated_at)
);

CREATE TABLE user_memory (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id VARCHAR(128) NOT NULL,
  memory_type VARCHAR(64) NOT NULL,
  content TEXT NOT NULL,
  summary VARCHAR(512),
  vector_id VARCHAR(128),
  collection_name VARCHAR(128),
  importance_score DOUBLE DEFAULT 0,
  confidence_score DOUBLE DEFAULT 0,
  status VARCHAR(32) DEFAULT 'ACTIVE',
  scope_type VARCHAR(32) DEFAULT 'USER',
  scope_id VARCHAR(128) DEFAULT 'default',
  source_session_id VARCHAR(128),
  source_message_id VARCHAR(128),
  source_type VARCHAR(64),
  access_count INT DEFAULT 0,
  last_access_time DATETIME,
  expire_time DATETIME,
  replaced_by BIGINT,
  version INT DEFAULT 1,
  metadata JSON,
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL,
  INDEX idx_user_status(user_id, status),
  INDEX idx_user_type_status(user_id, memory_type, status),
  INDEX idx_scope_status(scope_type, scope_id, status),
  INDEX idx_vector_id(vector_id)
);

CREATE TABLE user_memory_log (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  memory_id BIGINT,
  action VARCHAR(64) NOT NULL,
  operator VARCHAR(64),
  before_content TEXT,
  after_content TEXT,
  create_time DATETIME NOT NULL,
  INDEX idx_memory_log_memory(memory_id)
);

CREATE TABLE user_memory_setting (
  user_id VARCHAR(128) PRIMARY KEY,
  enable_write BOOLEAN NOT NULL DEFAULT TRUE,
  enable_recall BOOLEAN NOT NULL DEFAULT TRUE,
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL
);

CREATE TABLE agent_tool_call_run (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  run_id VARCHAR(64) NOT NULL UNIQUE,
  user_id VARCHAR(128) NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  mode VARCHAR(32) NOT NULL,
  provider VARCHAR(64),
  model VARCHAR(128),
  input_summary TEXT,
  final_answer TEXT,
  status VARCHAR(32) NOT NULL,
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL,
  INDEX idx_agent_run_user(user_id, create_time),
  INDEX idx_agent_run_session(session_id, create_time)
);

CREATE TABLE agent_tool_call_step (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  run_id VARCHAR(64) NOT NULL,
  tool_call_id VARCHAR(128),
  tool_name VARCHAR(128) NOT NULL,
  arguments_summary TEXT,
  result_summary TEXT,
  error_code VARCHAR(64),
  error_message TEXT,
  retryable BOOLEAN DEFAULT FALSE,
  status VARCHAR(32) NOT NULL,
  duration_ms BIGINT DEFAULT 0,
  create_time DATETIME NOT NULL,
  INDEX idx_agent_step_run(run_id, create_time)
);

CREATE TABLE rag_eval_dataset (
  id VARCHAR(64) PRIMARY KEY,
  kb_id VARCHAR(64) NOT NULL,
  name VARCHAR(255),
  description TEXT,
  owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user',
  create_time DATETIME,
  INDEX idx_eval_dataset_owner(owner_user_id, create_time)
);

CREATE TABLE rag_eval_question (
  id VARCHAR(64) PRIMARY KEY,
  dataset_id VARCHAR(64) NOT NULL,
  question TEXT NOT NULL,
  expected_doc_id VARCHAR(64),
  expected_chunk_ids JSON,
  answer_keywords JSON,
  expected_answer TEXT,
  category VARCHAR(128),
  create_time DATETIME,
  INDEX idx_dataset_id(dataset_id)
);

CREATE TABLE rag_eval_run (
  id VARCHAR(64) PRIMARY KEY,
  dataset_id VARCHAR(64) NOT NULL,
  kb_id VARCHAR(64) NOT NULL,
  name VARCHAR(255),
  status VARCHAR(32) NOT NULL,
  config JSON,
  metrics JSON,
  owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user',
  create_time DATETIME,
  start_time DATETIME,
  end_time DATETIME,
  INDEX idx_dataset_id(dataset_id),
  INDEX idx_eval_run_owner(owner_user_id, create_time)
);

-- rag_eval_run.metrics JSON includes:
-- total, hitRateAtK, recallAtK, mrr, contextPrecision, contextRecall,
-- answerRelevancy, faithfulness, hallucinationRate, refusalRate,
-- passed, failureReasons, thresholds, diagnosis, strategyVersion,
-- sampleSizeWarning.

CREATE TABLE rag_eval_run_item (
  id VARCHAR(64) PRIMARY KEY,
  run_id VARCHAR(64) NOT NULL,
  question TEXT NOT NULL,
  expected_answer TEXT,
  answer_text MEDIUMTEXT,
  returned_chunk_ids JSON,
  hit BOOLEAN,
  first_rank INT,
  context_precision DOUBLE,
  context_recall DOUBLE,
  answer_relevancy DOUBLE,
  faithfulness DOUBLE,
  hallucinated BOOLEAN,
  refused BOOLEAN,
  error_message TEXT,
  create_time DATETIME,
  INDEX idx_run_id(run_id)
);

CREATE TABLE prompt_template (
  id VARCHAR(64) PRIMARY KEY,
  scene VARCHAR(128) NOT NULL,
  name VARCHAR(255) NOT NULL,
  description TEXT,
  status VARCHAR(32) NOT NULL,
  active_version_id VARCHAR(64),
  owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user',
  visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE',
  create_time DATETIME NOT NULL,
  update_time DATETIME NOT NULL,
  INDEX idx_scene(scene),
  INDEX idx_prompt_owner(owner_user_id, scene, update_time)
);

CREATE TABLE prompt_template_version (
  id VARCHAR(64) PRIMARY KEY,
  template_id VARCHAR(64) NOT NULL,
  version_no INT NOT NULL,
  content MEDIUMTEXT NOT NULL,
  variables JSON,
  status VARCHAR(32) NOT NULL,
  create_time DATETIME NOT NULL,
  INDEX idx_template_id(template_id)
);

CREATE TABLE prompt_call_log (
  id VARCHAR(64) PRIMARY KEY,
  template_id VARCHAR(64),
  version_id VARCHAR(64),
  scene VARCHAR(128),
  owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user',
  variables_json JSON,
  rendered_prompt MEDIUMTEXT,
  caller VARCHAR(128),
  success BOOLEAN,
  latency_ms BIGINT,
  create_time DATETIME NOT NULL,
  INDEX idx_scene(scene),
  INDEX idx_template_id(template_id),
  INDEX idx_prompt_log_owner(owner_user_id, create_time)
);
