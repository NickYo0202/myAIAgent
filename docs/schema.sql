CREATE TABLE user_account (
  id BIGINT PRIMARY KEY,
  username VARCHAR(64) NOT NULL,
  password_hash VARCHAR(128) NOT NULL,
  role VARCHAR(32) NOT NULL,
  create_time DATETIME NOT NULL
);

CREATE TABLE chat_session (
  id VARCHAR(64) PRIMARY KEY,
  user_id BIGINT,
  title VARCHAR(255),
  create_time DATETIME NOT NULL
);

CREATE TABLE chat_message (
  id BIGINT PRIMARY KEY,
  session_id VARCHAR(64) NOT NULL,
  role VARCHAR(32) NOT NULL,
  content TEXT NOT NULL,
  create_time DATETIME NOT NULL
);

-- Upgrade: RAG memory, hallucination control, and evaluation
ALTER TABLE chat_session
  ADD COLUMN summary TEXT,
  ADD COLUMN summary_token_count INT DEFAULT 0,
  ADD COLUMN last_summary_message_id BIGINT,
  ADD COLUMN update_time DATETIME;

ALTER TABLE chat_message
  ADD COLUMN token_count INT DEFAULT 0,
  ADD COLUMN summarized TINYINT DEFAULT 0,
  ADD COLUMN metadata JSON;

CREATE TABLE rag_document (
  document_id VARCHAR(64) PRIMARY KEY,
  name VARCHAR(255) NOT NULL,
  content_type VARCHAR(128),
  chunk_count INT DEFAULT 0,
  create_time DATETIME NOT NULL
);

CREATE TABLE knowledge_chunk (
  id VARCHAR(64) PRIMARY KEY,
  kb_id VARCHAR(64) NOT NULL,
  doc_id VARCHAR(64) NOT NULL,
  chunk_index INT NOT NULL,
  title VARCHAR(255),
  section VARCHAR(255),
  page INT DEFAULT 0,
  content MEDIUMTEXT NOT NULL,
  summary TEXT,
  metadata JSON,
  vector_id VARCHAR(128),
  sparse_vector_id VARCHAR(128),
  token_count INT DEFAULT 0,
  source VARCHAR(512),
  tags JSON,
  create_time DATETIME,
  INDEX idx_doc_id(doc_id),
  INDEX idx_kb_id(kb_id)
);

CREATE TABLE user_memory (
  id BIGINT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  memory_type VARCHAR(64),
  content TEXT NOT NULL,
  vector_id VARCHAR(128),
  importance_score DECIMAL(5, 2) DEFAULT 0,
  source_session_id BIGINT,
  source_message_id BIGINT,
  create_time DATETIME,
  update_time DATETIME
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
  create_time DATETIME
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
  create_time DATETIME,
  start_time DATETIME,
  end_time DATETIME,
  INDEX idx_dataset_id(dataset_id)
);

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
