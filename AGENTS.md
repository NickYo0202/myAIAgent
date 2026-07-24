# AGENTS.md

This file provides guidance to Codex (Codex.ai/code) when working with code in this repository.

## Build & Run

```bash
# Build a specific module + dependencies
mvn -pl chat-service -am install -Dmaven.test.skip=true

# Run a single service locally
mvn -pl chat-service -am spring-boot:run

# Run all services + infra via Docker
cd docker && docker compose up --build

# Python agent
cd python-agent && pip install -r requirements.txt && uvicorn app.main:app --reload --port 8100
```

JDK 17 + Maven 3.8+ required. Python 3.11 for the agent service.

## Verification Preference

When validating Java/Maven changes, prefer Docker-based verification so the build uses the required JDK 17 + Maven 3.8+ toolchain instead of the host Maven version.

## 功能开发交付约定

- 每个新功能必须从目标基线创建 `codex/<feature-slug>` 独立分支，并在隔离 worktree 中开发，不得混入主工作区已有修改。
- 每次功能完成必须创建 `docs/feature-upgrades/YYYY-MM-DD-<feature-slug>-completion.md`。
- 升级完成报告必须包含：完成条目、API/数据库/配置变化、验证命令与真实结果、迁移兼容性、风险和未完成事项。
- 未完成必要验证或未生成升级完成报告，不得声明功能完成。
- 报告只能描述代码已经实现并验证的能力；规划能力必须明确标注为未实现。

## Architecture

Multi-module Maven project (Spring Boot 3.3.5, Java 17). Workflow is intentionally out of scope for the current product stage; `workflow-service` has been removed.

| Module | Port | Role |
|--------|------|------|
| `common` | — | Shared `ApiResponse<T>` record (`code=0` success, `code=-1` failure) |
| `gateway-service` | 8088 | Health-check entrypoint |
| `auth-service` | 8081 | Login/user info stubs |
| `chat-service` | 8082 | Sessions, SSE streaming, model routing, long-term memory |
| `rag-service` | 8083 | Document chunking, Milvus vector search, hybrid retrieval |
| `agent-service` | 8085 | Java→Python agent proxy |
| `image-service` | 8086 | Text-to-image task queue |
| `model-service` | 8087 | Model list & scene routing |
| `python-agent` | 8100 | FastAPI Plan & Execute / ReAct agent |
| `frontend` | — | Static SPA served via Nginx at `:8080` |

All services containerized via `Dockerfile.service` (multi-stage: Maven build → thin JRE image). Docker Compose also runs MySQL 8.4, Redis 7.4, MinIO, Milvus 2.6, and a BGE embedding service (`bge-small-zh-v1.5`, 512-dim).

## Key Design Patterns

**Model routing** (`chat-service`): DeepSeek primary → Qwen fallback → local static answer. Configured via `DEEPSEEK_API_KEY`, `QWEN_API_KEY` env vars. Both chat-service and rag-service use this pattern independently.

**API format**: All responses wrap in `ApiResponse<T>` with `code`, `message`, `data`. Frontend checks `payload.code !== 0` for errors.

**Long-term memory** (current feature branch): `LongTermMemorySupport.java` — ~1100-line file containing the full memory subsystem: Spring component `LongTermMemoryService`, MySQL repository (`user_memory` table), Milvus vector store, BGE embedding via HTTP, local embedding fallback, LLM-based memory extraction, and duplicate detection. Enabled via `agent.memory.*` properties. The `MemoryController` inside `ChatController.java` exposes `/api/memory/*` endpoints (list, save, search, delete, clear, settings).

**Chat flow** (`/api/chat/send`): session lookup → query rewrite (heuristic, no LLM call for standalone knowledge questions) → long-term memory search → knowledge base query → if KB misses, fall back to LLM with memory context → auto-capture memories after response.

**Frontend**: Vanilla JS SPA with 4 views (chat, knowledge, memory, image). Uses Nginx reverse-proxy so all `/api/*` calls go to the appropriate backend service.

## Environment Variables for Chat

`DEEPSEEK_API_KEY`, `DEEPSEEK_BASE_URL`, `DEEPSEEK_MODEL` — primary LLM
`QWEN_API_KEY`, `QWEN_BASE_URL`, `QWEN_MODEL` — fallback LLM
`RAG_BASE_URL` — RAG service endpoint (default `http://rag-service:8083/api/rag`)
`AGENT_MEMORY_ENABLED` — toggle long-term memory (default `true`)
`BGE_BASE_URL`, `MILVUS_URI` — embedding and vector store endpoints
