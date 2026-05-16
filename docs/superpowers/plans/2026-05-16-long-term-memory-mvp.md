# Long-Term Memory MVP Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement the long-term memory MVP from the two design documents with MySQL as the source of truth, Milvus for semantic recall, Chat pre-recall, Chat post-extraction, and a minimal frontend management UI.

**Architecture:** Keep changes scoped to existing Spring Boot services. `chat-service` owns public memory APIs, MySQL persistence, BGE embedding calls, Milvus memory vectors, Chat integration, and the minimal frontend management surface.

**Tech Stack:** Spring Boot, JDBC, MySQL, Milvus Java SDK, BGE embedding service, DeepSeek/Qwen-compatible chat completions, vanilla frontend.

---

### Task 1: Configuration And Schema

**Files:**
- Modify: `chat-service/pom.xml`
- Modify: `chat-service/src/main/resources/application.yml`
- Modify: `docker/docker-compose.yml`
- Create: `chat-service/src/main/java/com/example/agentplatform/chat/LongTermMemorySupport.java`

- [x] Add JDBC, MySQL, test, and Milvus dependencies to `chat-service`.
- [x] Add Spring datasource and `agent.memory.*` defaults to `application.yml`.
- [x] Add datasource, BGE, Milvus, and memory environment variables to `chat-service` in compose.
- [x] Add startup schema initialization for `user_memory`, `user_memory_log`, and `user_memory_setting`.
- [x] Verify with Docker build because local Maven is 3.3.9/JDK 8 and cannot compile this project.

### Task 2: Memory CRUD API

**Files:**
- Modify: `chat-service/src/main/java/com/example/agentplatform/chat/ChatController.java`
- Modify: `chat-service/src/main/java/com/example/agentplatform/chat/LongTermMemorySupport.java`

- [x] Replace JSON-backed memory endpoints with MySQL-backed long-term memory service.
- [x] Implement `GET /api/memory/list`.
- [x] Implement `POST /api/memory/save`.
- [x] Implement `POST /api/memory/search`.
- [x] Implement `DELETE /api/memory/{memoryId}`.
- [x] Implement `POST /api/memory/clear`.
- [x] Implement `GET /api/memory/settings`.
- [x] Implement `POST /api/memory/settings`.
- [x] Verify save/list/delete with curl through nginx.

### Task 3: Embedding, Milvus, Search, And Dedup

**Files:**
- Modify: `chat-service/src/main/java/com/example/agentplatform/chat/LongTermMemorySupport.java`

- [x] Implement BGE embedding client with local hash-vector fallback.
- [x] Implement Milvus memory vector store with local fallback.
- [x] Save memory as `PENDING_VECTOR`, write vector, then mark `ACTIVE`.
- [x] Search by backend-controlled `userId`, `status=ACTIVE`, and scope.
- [x] Rank by `vectorScore * 0.75 + importanceScore * 0.25`.
- [x] Skip duplicate inserts when similarity is `>= 0.92`.
- [x] Verify duplicate save does not create a second ACTIVE memory.

### Task 4: Chat Integration And Extraction

**Files:**
- Modify: `chat-service/src/main/java/com/example/agentplatform/chat/ChatController.java`
- Modify: `chat-service/src/main/java/com/example/agentplatform/chat/LongTermMemorySupport.java`

- [x] Search long-term memory after Query Rewrite and before answering.
- [x] Pass memory context to the answer router without changing frontend calls.
- [x] Make explicit "记住 / 以后 / 后续统一" messages save synchronously.
- [x] Run non-explicit extraction asynchronously after assistant reply.
- [x] Use DeepSeek first, Qwen fallback, then heuristic fallback for extraction.
- [x] Ensure extraction failure never fails `/api/chat/send`.
- [x] Verify a new session can recall memory saved in an earlier session.

### Task 5: Compensation And Settings

**Files:**
- Modify: `chat-service/src/main/java/com/example/agentplatform/chat/LongTermMemorySupport.java`

- [x] Add scheduled retry for `PENDING_VECTOR` memories.
- [x] Support write/recall settings.
- [x] Ensure deleted memories are not recalled.
- [x] Verify disabling write prevents new memory creation.
- [x] Verify disabling recall prevents prompt memory injection.

### Task 6: Minimal Frontend UI

**Files:**
- Modify: `frontend/index.html`
- Modify: `frontend/src/app.js`
- Modify: `frontend/src/styles.css`

- [x] Add a minimal "长期记忆" view.
- [x] Show memory list.
- [x] Add manual save form.
- [x] Add search form.
- [x] Add delete and clear controls.
- [x] Add write/recall toggles.
- [x] Verify UI HTML through `http://127.0.0.1:8080/`.

### Task 7: Verification And Docs

- [x] Run Docker build for `chat-service`; local Maven cannot compile because it is 3.3.9/JDK 8.
- [x] Run `docker compose -f docker/docker-compose.yml up -d --build mysql milvus bge-service chat-service nginx`.
- [x] Verify MySQL tables: `user_memory`, `user_memory_log`, `user_memory_setting`.
- [x] Verify manual save writes `ACTIVE` memory.
- [x] Verify memory search returns scored hits.
- [x] Verify duplicate manual save returns the existing memory instead of creating another ACTIVE record.
- [x] Verify Chat in a new session can answer from long-term memory.
- [x] Verify deleted memories are not returned by list/search.
- [x] Add guard so memory lookup questions such as "你还记得..." are not written as new long-term memories.
- [ ] Add focused automated tests.

### Known Follow-Ups

- Chat post-extraction can create a semantically similar memory when the model rewrites the memory text and similarity is below `0.92`; this matches the documented MVP threshold, but a future improvement should add normalized-text duplicate detection.
- A plan file was accidentally created in `/Users/nickyo/Documents/New project 2/docs/superpowers/plans/2026-05-16-long-term-memory-mvp.md`; it was not deleted because deleting files requires confirmation.
