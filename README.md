# 企业级 AI Agent 平台

基于 PRD 创建的本地工程骨架，覆盖 AI 对话、RAG、Agent、工作流、文生图、多模型管理、认证与网关模块。

## 目录

- `gateway-service`: API 网关健康检查入口
- `auth-service`: 登录与用户信息演示接口
- `chat-service`: 会话管理、上下文拼接、SSE 流式聊天
- `rag-service`: 文档切片与知识库问答演示
- `agent-service`: Java 到 Python Agent 的代理服务
- `workflow-service`: DAG 工作流执行顺序校验
- `image-service`: 文生图任务队列入口
- `model-service`: 模型列表与场景路由
- `python-agent`: FastAPI Agent 服务，含 Plan & Execute/ReAct 和工具调用
- `frontend`: 静态演示控制台
- `docker`: 本地 Docker Compose 与 Nginx 配置

## 运行要求

- JDK 17
- Maven 3.8+
- Python 3.11
- Docker Desktop，可选

当前机器默认 Java/Python 版本低于目标要求，因此完整构建前请先切换运行时。

## 本地启动

Python Agent:

```bash
cd python-agent
python3.11 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --reload --port 8100
```

Java 服务示例:

```bash
mvn -pl chat-service -am spring-boot:run
mvn -pl agent-service -am spring-boot:run -Dspring-boot.run.arguments=--server.port=8085
```

Docker:

```bash
cd docker
docker compose up --build
```

默认命令会启动完整平台应用、Python Agent、MySQL、Redis、RabbitMQ、MinIO、Milvus、轻量 BGE embedding 服务、Nginx。聊天服务优先调用 DeepSeek，DeepSeek 请求失败时自动降级到 Qwen。启动前请配置模型 Key：

```bash
export DEEPSEEK_API_KEY=你的_deepseek_key
export DEEPSEEK_BASE_URL=https://api.deepseek.com
export DEEPSEEK_MODEL=deepseek-chat
export QWEN_API_KEY=你的_qwen_key
export QWEN_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
export QWEN_MODEL=qwen3.6-plus
docker compose up --build
```


RAG 知识库默认使用 Milvus + bge-small-zh-v1.5：

```bash
export RAG_VECTOR_STORE=milvus
export RAG_EMBEDDING_PROVIDER=bge
export MILVUS_URI=http://milvus:19530
export MILVUS_COLLECTION=agent_knowledge_chunks_bge_small_zh
export BGE_BASE_URL=http://bge-service/v1
export BGE_MODEL=bge-small-zh-v1.5
export BGE_DIMENSIONS=512
```

`bge-service` 首次启动会下载 bge-small-zh-v1.5 模型，模型约 95.8MB，耗时取决于网络和机器性能。模型服务暂不可用时，RAG 服务会自动回退到本地 embedding，知识库接口不会整体不可用。

启动后访问：

- 前端统一入口: `http://localhost:8080`
- Gateway: `http://localhost:8088`
- Auth Service: `http://localhost:8081`
- Chat Service: `http://localhost:8082`
- RAG Service: `http://localhost:8083`
- Workflow Service: `http://localhost:8084`
- Agent Service: `http://localhost:8085`
- Image Service: `http://localhost:8086`
- Model Service: `http://localhost:8087`
- Python Agent: `http://localhost:8100`

通过 Nginx 统一入口访问 API 时，直接使用 `http://localhost:8080/api/...`。

## 核心接口

- `POST /api/chat/session`
- `POST /api/chat/send`
- `GET /api/chat/stream`
- `POST /api/rag/documents`
- `POST /api/rag/query`
- `POST /api/agents/execute`
- `POST /api/workflows/execute`
- `POST /api/images/generate`
- `GET /api/models`

更多示例见 `docs/api-examples.http`。

## 后续接入点

- 将 `chat-service` 的 DeepSeek/Qwen 调用增强为可观测、可重试、可计费的模型网关
- 将 `rag-service` 的简单重排升级为独立 Rerank 模型服务
- 将 `python-agent` 的启发式规划替换为 LangGraph 状态图
- 将 `auth-service` 演示 token 替换为 JWT + RBAC
- 将 `image-service` 队列任务接入 RabbitMQ + ComfyUI
