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

CREATE TABLE workflow (
  id BIGINT PRIMARY KEY,
  name VARCHAR(128) NOT NULL,
  config JSON NOT NULL
);

CREATE TABLE workflow_node (
  id BIGINT PRIMARY KEY,
  workflow_id BIGINT NOT NULL,
  type VARCHAR(64) NOT NULL,
  config JSON NOT NULL
);

CREATE TABLE workflow_edge (
  id BIGINT PRIMARY KEY,
  workflow_id BIGINT NOT NULL,
  source BIGINT NOT NULL,
  target BIGINT NOT NULL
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

CREATE TABLE knowledge_chunk (
  id BIGINT PRIMARY KEY,
  kb_id BIGINT NOT NULL,
  doc_id BIGINT NOT NULL,
  chunk_index INT NOT NULL,
  title VARCHAR(255),
  section VARCHAR(255),
  content TEXT NOT NULL,
  summary TEXT,
  metadata JSON,
  vector_id VARCHAR(128),
  sparse_vector_id VARCHAR(128),
  token_count INT DEFAULT 0,
  create_time DATETIME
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

CREATE TABLE rag_eval_dataset (
  id BIGINT PRIMARY KEY,
  kb_id BIGINT NOT NULL,
  name VARCHAR(255),
  description TEXT,
  create_time DATETIME
);

CREATE TABLE rag_eval_question (
  id BIGINT PRIMARY KEY,
  dataset_id BIGINT NOT NULL,
  question TEXT NOT NULL,
  expected_doc_id BIGINT,
  expected_chunk_ids JSON,
  answer_keywords JSON,
  create_time DATETIME
);
