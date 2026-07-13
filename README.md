# 企业级 AI Agent 平台

本项目是一个本地可一键启动的企业级 AI Agent 平台第一版，覆盖 AI 对话、知识库 RAG、长期记忆、Agent 工具调用、文生图、多模型调用、认证与网关模块。当前已落地单租户多用户体系与 JWT 鉴权，业务入口按用户隔离；多租户、团队共享和更复杂权限模型仍明确不在这一版范围内。当前重点能力是基于 MySQL + Milvus + BGE + 本地 BM25 的持久化 RAG、RAG Evaluation Center，以及 MySQL + Milvus 的 Memory 2.0。工作流功能当前不做，相关后端模块已移除。

## 目录

- `gateway-service`: API 网关健康检查入口
- `auth-service`: 单租户多用户注册、登录、JWT 与 refresh session
- `chat-service`: 会话管理、上下文拼接、真实 SSE 流式聊天
- `rag-service`: 文档导入、切片、RRF 混合召回、BGE rerank 精排与知识库问答
- `agent-service`: Java 对外 Agent API，负责 JWT 鉴权、审计边界以及代理 Python Agent
- `prompt-service`: Prompt 模板管理、渲染与调用日志
- `image-service`: 文生图任务队列入口
- `model-service`: 模型列表与场景路由
- `python-agent`: FastAPI 内部执行服务，供 `agent-service` 通过 Docker 内网调用 Plan & Execute/ReAct 与工具执行
- `frontend`: 静态演示控制台
- `docker`: 本地 Docker Compose 与 Nginx 配置

## 运行要求

- JDK 17
- Maven 3.8+
- Python 3.11
- Docker Desktop，可选

当前机器默认 Java/Python 版本低于目标要求，因此完整构建前请先切换运行时。

## 本地启动

Python Agent（仅本地直连调试；Docker 部署下对外入口仍是 `agent-service`）:

```bash
cd python-agent
python3.11 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --reload --port 8100
```

Java 服务示例:

```bash
export AUTH_JWT_SECRET=本地开发用长随机字符串
# 可选，默认分别为 PT2H / P30D
export AUTH_JWT_ACCESS_TOKEN_TTL=PT2H
export AUTH_JWT_REFRESH_TOKEN_TTL=P30D

mvn -pl chat-service -am spring-boot:run
mvn -pl agent-service -am spring-boot:run -Dspring-boot.run.arguments=--server.port=8085
```

Docker:

```bash
cd docker
docker compose up --build
```

默认命令会启动完整平台应用、Python Agent、MySQL、Redis、MinIO、Milvus、同时承载 embedding 与 rerank 的 BGE 服务、Nginx。Docker Compose 中的 Python Agent 仅暴露在 Compose 内部网络，由 `agent-service` 通过 `http://python-agent:8100` 调用；外部统一通过 Java `agent-service` 的鉴权入口访问。聊天服务优先调用 DeepSeek，DeepSeek 请求失败时自动降级到 Qwen。启动前请配置 JWT 与模型 Key：

```bash
export AUTH_JWT_SECRET=本地开发用长随机字符串
export DEEPSEEK_API_KEY=你的_deepseek_key
export DEEPSEEK_BASE_URL=https://api.deepseek.com
export DEEPSEEK_MODEL=deepseek-chat
export QWEN_API_KEY=你的_qwen_key
export QWEN_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
export QWEN_MODEL=qwen3.6-plus
docker compose up --build
```


RAG 知识库默认使用 Milvus + bge-small-zh-v1.5 embedding，并启用 RRF 融合与 BGE reranker 精排：

```bash
export RAG_VECTOR_STORE=milvus
export RAG_EMBEDDING_PROVIDER=bge
export MILVUS_URI=http://milvus:19530
export MILVUS_COLLECTION=agent_knowledge_chunks_bge_small_zh
export BGE_BASE_URL=http://bge-service/v1
export BGE_MODEL=bge-small-zh-v1.5
export BGE_DIMENSIONS=512
export RAG_RRF_K=60
export RAG_RERANK_ENABLED=true
export RAG_RERANK_BASE_URL=http://bge-service:81/v1
export RAG_RERANK_MODEL=bge-reranker-base
export RAG_RERANK_CANDIDATE_TOP_N=40
```

`bge-service` 首次启动会下载两个模型：`BAAI/bge-small-zh-v1.5` 用于 embedding，`BAAI/bge-reranker-base` 用于 query-document rerank。两者不是同一个模型；Docker Compose 中仍只有一个 `bge-service`，但容器内部会同时启动 embedding 进程 `:80` 和 rerank 进程 `:81`，并共用 `bge-data` volume 缓存模型。RAG 检索先保留 Milvus dense 与本地 BM25 两路召回，用 RRF 解决两路分数尺度不一致的问题，再取候选集调用 reranker 精排；reranker 超时或失败时会 fail-open 回退到 RRF 排序。模型服务暂不可用时，RAG 服务会自动回退到本地 embedding，知识库接口不会整体不可用。

启动后访问：

- 前端统一入口: `http://localhost:8080`
- Gateway: `http://localhost:8088`
- Auth Service: `http://localhost:8081`
- Chat Service: `http://localhost:8082`
- RAG Service: `http://localhost:8083`
- Agent Service: `http://localhost:8085`
- Prompt Service: `http://localhost:8089`
- Image Service: `http://localhost:8086`
- Model Service: `http://localhost:8087`
- Python Agent: Docker Compose 下不对宿主机暴露端口，仅供 `agent-service` 通过 `http://python-agent:8100` 访问

通过 Nginx 统一入口访问 API 时，直接使用 `http://localhost:8080/api/...`。Nginx 不再提供直通 Python Agent 的公开路由。

## 认证与用户隔离

当前分支已经完成第一版单租户多用户认证体系：

- 注册/登录入口：`POST /api/auth/register`、`POST /api/auth/login`
- Token 续期与退出：`POST /api/auth/refresh`、`POST /api/auth/logout`
- 当前用户与资料维护：`GET /api/auth/me`、`PUT /api/users/me`、`PUT /api/users/me/password`

本地启动要求：

- 所有需要解析 JWT 的 Java 服务都必须配置 `AUTH_JWT_SECRET`
- `AUTH_JWT_ACCESS_TOKEN_TTL`、`AUTH_JWT_REFRESH_TOKEN_TTL` 为可选配置，默认分别为 `PT2H`、`P30D`
- 前端登录页和认证 API 都可以完成注册/登录，再将返回的 `accessToken` / `refreshToken` 用于后续调用

API 鉴权行为：

- 受保护的业务接口 `/api/**` 请求需要携带 `Authorization: Bearer <accessToken>`
- 缺失、非法或过期 access token 会返回 `401`
- 非管理员访问 `/api/admin/**` 会返回 `403`
- 各业务服务以 JWT 解析出的 `CurrentUser` 作为用户身份来源；前端和请求体中的 `userId` 不作为可信身份依据

聊天流式输出使用模型原生 streaming：`POST /api/chat/stream` 会返回 `meta/token/metrics/error/done` SSE 事件。SSE replay buffer 使用 Redis Stream 保存短期事件，默认 TTL 30 分钟；客户端断线后可携带 `streamId + lastEventId` 重新请求补发缺失事件。Redis 不可用时，单实例会回退到进程内短期 buffer。

对话数据以 MySQL 消息行为真相存储，按会话序号 Append Only 写入；仅流式生成中的助手消息允许通过 `content_revision` CAS 更新正文。Redis 缓存最近 20 条消息并用 MySQL 尾序号校验。流式正文按 250ms 或 1KB 完整快照刷盘，摘要任务通过 Redis Streams 异步消费，并由 MySQL 摘要水位补发。热表超过 500 条时保留 100 条，闲置 30 天时保留 20 条，其余已摘要终态消息迁入 `chat_message_archive`。

摘要与归档后台任务默认关闭，便于安全切换新写路径。上线前先备份 MySQL 并短暂停止 `chat-service` 写流量，部署支持新表结构的版本后验证普通发送、流式发送和历史读取，再设置 `AGENT_CHAT_SUMMARY_ENABLED=true`；摘要水位稳定后再设置 `AGENT_CHAT_ARCHIVE_ENABLED=true`。新旧全量写实现不得同时运行，回滚版本也必须支持新表结构，不能恢复会删除并重插消息的旧实现。

## 核心接口

- `POST /api/chat/session`
- `POST /api/chat/send`
- `POST /api/chat/stream`
- `GET /api/chat/session/{sessionId}/messages?beforeSequence={exclusive}&limit={1..200}`
- `POST /api/rag/documents`
- `POST /api/rag/query`
- `POST /api/agents/execute`
- `POST /api/images/generate`
- `GET /api/models`

更多示例见 `docs/api-examples.http`。

## 后续接入点

- 将 `chat-service` 的 DeepSeek/Qwen 调用增强为可观测、可重试、可计费的模型网关
- 将 `rag-service` 的 reranker 调用增强为更完整的可观测、限流和熔断能力
- 将 `python-agent` 的启发式规划替换为 LangGraph 状态图
- 补充管理员控制台、审计视图、配额治理和 SSO/OIDC
