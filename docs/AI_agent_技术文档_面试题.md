# AI_agent 技术文档与面试准备

本文档基于当前项目代码实现整理，目标是用通俗语言说明：这个 AI Agent 平台做了什么、怎么做的、关键技术点是什么、开发过程中遇到过哪些问题、如何解决，以及面试时可能被问到的问题和参考回答。

注意：文档不会记录真实 API Key。所有密钥都应通过环境变量注入，例如 `DEEPSEEK_API_KEY`、`QWEN_API_KEY`、`DASHSCOPE_API_KEY`。

## 1. 项目概述

`AI_agent` 是一个本地可一键启动的企业级 AI Agent 平台原型，覆盖以下能力：

- AI 对话：前端聊天窗口调用后端聊天服务。
- RAG 知识库问答：支持上传 PDF、DOCX、TXT、Markdown，切片、向量化、检索和回答。
- Agent 执行：Java Agent 服务代理到 Python FastAPI Agent，支持简单 Plan & Execute / ReAct。
- 文生图：前端输入描述，后端调用通义千问 / DashScope 文生图接口返回图片。
- 多模型调用：对话模型优先 DeepSeek，失败后兜底 Qwen。
- 基础设施：Docker Compose 启动 MySQL、Milvus、BGE embedding 服务、Redis、MinIO、Nginx 等。
- 工作流：当前阶段明确不做，后端 `workflow-service`、Nginx 路由、Docker 服务和数据库设计已移除。

当前项目重点完成的是“核心 RAG 能力”“长期记忆 MVP”和“本地完整服务启动链路”。真实模型流式输出、完整模型管理后台、生产级权限体系等仍属于后续增强方向。

## 2. 总体架构

```mermaid
flowchart LR
    U["用户浏览器"] --> N["Nginx :8080"]
    N --> FE["静态前端 frontend"]
    N --> CHAT["chat-service :8082"]
    N --> RAG["rag-service :8083"]
    N --> AGENT["agent-service :8085"]
    N --> IMG["image-service :8086"]
    N --> AUTH["auth-service :8081"]
    N --> MODEL["model-service :8087"]

    CHAT --> RAG
    CHAT --> DS["DeepSeek API"]
    CHAT --> QWEN["Qwen API"]

    RAG --> MYSQL["MySQL: 文档与切片元数据"]
    RAG --> MILVUS["Milvus: 向量检索"]
    RAG --> BGE["bge-service: embedding :80 / rerank :81"]
    RAG --> BM25["本地 BM25 索引"]

    AGENT --> PY["python-agent FastAPI :8100"]
    PY --> TOOLS["weather / calculator / knowledge_search"]

    IMG --> DASH["DashScope 文生图 API"]
```

简单理解：

- Nginx 是统一入口，用户只访问 `http://localhost:8080`。
- 前端负责展示聊天、知识库、文生图界面。
- Chat 服务负责会话、上下文、RAG 调用。
- RAG 服务负责知识库的导入、切片、向量检索、关键词检索、回答生成和防幻觉校验。
- Milvus 存向量，MySQL 存文档和切片元数据，BGE 服务负责生成 embedding 和 rerank 分数。
- Agent 服务是 Java 到 Python Agent 的代理层。

## 3. 技术栈

| 层级 | 技术 |
| --- | --- |
| 前端 | 原生 HTML / CSS / JavaScript |
| 后端 | Java 17、Spring Boot、Spring Web、Spring WebFlux、MyBatis |
| RAG 文档解析 | Apache PDFBox、Apache POI |
| 向量数据库 | Milvus 2.6.x |
| Embedding | BAAI/bge-small-zh-v1.5，通过 HuggingFace text-embeddings-inference 镜像提供 |
| Rerank | BAAI/bge-reranker-base，与 embedding 同属 `bge-service` 容器但不是同一个模型 |
| 关键词检索 | 本地 Java BM25 fallback |
| 数据库 | MySQL 8.4 |
| Agent | Python 3.11、FastAPI |
| 编排 | Docker Compose、Nginx |
| 模型 API | DeepSeek、Qwen、DashScope 文生图 |

当前项目开发约定：

- Maven 构建优先使用国内阿里云 Maven 镜像。项目提供 `docker/maven-settings-aliyun.xml`，可通过 Maven `-s` 参数使用。
- Maven 打包默认跳过测试，例如：`mvn -s docker/maven-settings-aliyun.xml -Dmaven.test.skip=true package`。
- Spring Boot 服务连接 MySQL 的业务持久层优先使用 MyBatis Mapper。
- MySQL 连接信息仍由 Spring Boot `spring.datasource.*` 读取，避免把数据库连接串、密码或 API Key 写死在代码里。

## 4. 目录结构

```text
AI_agent/
  auth-service/       登录和用户信息演示接口
  chat-service/       对话、会话记忆、RAG 调用入口
  rag-service/        文档导入、切片、检索、问答、评测
  agent-service/      Java 代理服务，调用 python-agent
  python-agent/       FastAPI Agent 执行器
  image-service/      文生图接口
  model-service/      模型列表与路由演示
  gateway-service/    网关健康检查入口
  common/             通用响应结构、Header 常量
  frontend/           静态前端页面
  docker/             docker-compose 与 nginx 配置
  docs/               数据库 schema、技术文档
```

## 5. 一键启动方式

进入 docker 目录启动：

```bash
cd /Users/nickyo/Documents/AI_agent/docker
docker compose up -d --build mysql milvus bge-service rag-service chat-service image-service agent-service python-agent auth-service model-service gateway-service nginx
```

访问：

```text
http://localhost:8080
```

常用检查命令：

```bash
docker compose ps
docker compose logs --tail=100 rag-service
docker compose logs --tail=100 chat-service
curl http://127.0.0.1:8080/api/rag/documents
```

模型 Key 推荐通过环境变量配置：

```bash
export DEEPSEEK_API_KEY=你的_deepseek_key
export QWEN_API_KEY=你的_qwen_key
export DASHSCOPE_API_KEY=你的_dashscope_key
```

不要把真实 Key 写入代码仓库。

## 6. 核心模块说明

### 6.1 frontend

前端是静态页面，由 Nginx 直接托管。当前有三个主要页面：

- 对话：调用 `/api/chat/send`。
- 知识库：上传文件、查看文档列表、删除文档、提交检索问题。
- 文生图：输入文字描述，调用后端图片生成接口。

已经实现的交互包括：

- 每条聊天消息展示时间。
- 知识库导入使用文件上传 UI。
- 文档列表显示文档名、类型、切片数、创建时间。
- 支持删除文档，同时后端同步删除向量和知识库切片。
- 前端删除了模型配置导航和工作流导航，模型配置不暴露给普通用户。

### 6.2 chat-service

聊天服务负责对话链路。核心类在：

```text
chat-service/src/main/java/com/example/agentplatform/chat/ChatController.java
```

主要能力：

- 创建会话：`POST /api/chat/session`
- 发送消息：`POST /api/chat/send`
- SSE 形式输出：`GET /api/chat/stream`
- 查询改写：`POST /api/query/rewrite`
- 短期上下文：保留最近消息。
- 会话摘要：当消息过多时生成简化摘要。
- 简单长期记忆：把包含“我希望、我想、优先、不要、以后”等信号的内容保存到本地 JSON。
- 优先从 RAG 知识库回答：当前聊天服务会先调用 RAG；如果知识库无依据，则回答“不知道”。

当前对话回答流程：

```mermaid
sequenceDiagram
    participant FE as 前端
    participant CHAT as chat-service
    participant RAG as rag-service
    participant KB as MySQL/Milvus/BM25

    FE->>CHAT: POST /api/chat/send
    CHAT->>CHAT: 保存用户消息与时间
    CHAT->>CHAT: 判断是否需要 query rewrite
    CHAT->>RAG: POST /api/rag/query
    RAG->>KB: 混合检索或结构化事实抽取
    KB-->>RAG: 返回相关切片
    RAG->>RAG: 生成答案并做 grounding check
    RAG-->>CHAT: 返回答案和来源
    CHAT->>CHAT: 保存助手消息与时间
    CHAT-->>FE: 返回助手消息
```

注意：`/api/chat/stream` 当前是把完整答案按空格拆分后模拟 SSE 输出，不是真正从模型 API 逐 token 流式返回。

### 6.3 rag-service

RAG 服务是当前项目最核心的部分。主要代码在：

```text
rag-service/src/main/java/com/example/agentplatform/rag/RagApplication.java
```

主要接口：

| 接口 | 作用 |
| --- | --- |
| `POST /api/rag/documents` | 导入纯文本内容 |
| `POST /api/rag/documents/upload` | 上传 PDF/DOCX/TXT/Markdown |
| `GET /api/rag/documents` | 查看已导入文档 |
| `DELETE /api/rag/documents/{documentId}` | 删除文档、切片和向量 |
| `POST /api/rag/retrieve` | 只检索，不生成最终答案 |
| `POST /api/rag/rerank` | 对候选 chunk 重排 |
| `POST /api/rag/compress` | 压缩上下文 |
| `POST /api/rag/query` | 检索并回答 |
| `POST /api/rag/evaluate` | 执行 RAG 评测 |
| `POST /api/rag/eval/datasets` | 创建评测数据集 |
| `GET /api/rag/eval/datasets` | 查看评测数据集 |

#### 6.3.1 文档导入流程

```mermaid
flowchart TD
    A["上传 PDF/DOCX/TXT/Markdown"] --> B["DocumentParser 提取文本"]
    B --> C["Chunker 结构化切片"]
    C --> D["BGE embedding 生成向量"]
    D --> E["Milvus 写入向量"]
    C --> F["MySQL 写入 document/chunk 元数据"]
    C --> G["本地 BM25 索引重建"]
    E --> H["返回 documentId 和 chunkIds"]
    F --> H
    G --> H
```

文档解析：

- PDF：使用 PDFBox 提取文本。
- DOCX：使用 Apache POI 提取段落文本。
- TXT / Markdown：按 UTF-8 读取。
- 扫描件 PDF 暂不支持 OCR，如果 PDF 没有可复制文本，会返回错误。

#### 6.3.2 切片策略

早期版本是固定 `512/50` 的简单窗口切片。当前版本改为配置化和结构化切片：

```text
RAG_CHUNK_SIZE=512
RAG_CHUNK_OVERLAP=80
```

当前切片逻辑：

1. 先识别标题和 section，例如：个人信息、联系方式、专业技能、工作经历、项目经历、实习经历、教育经历。
2. 如果是简历类 section，例如项目经历、工作经历、实习经历，则优先按每段经历切分。
3. 如果无法识别结构，则回退到普通文本窗口切片。
4. 每个 chunk 会保存元数据：`documentId`、`title`、`section`、`page`、`tags`、`tokenCount`、`metadata`、`vectorId`、`sparseVectorId`、`content`。

这样做的原因：

- 固定 512 字符切片可能把一个项目经历切成两半，导致回答“有哪些项目”时漏项目。
- 简历类问题通常是结构化事实题，按“项目经历 / 工作经历 / 技能 / 联系方式”切比纯字符窗口更准确。
- overlap 不是越大越好，过大会重复召回相似内容，过小又可能丢失上下文。

#### 6.3.3 检索策略

当前 RAG 使用混合检索：

- Dense 向量检索：BGE embedding + Milvus。
- Keyword 关键词检索：本地 Java BM25。
- 初排融合：RRF，按 dense rank 和 BM25 rank 计算 `1 / (RAG_RRF_K + rank)` 后按 chunkId 合并。
- 精排：RRF topN 候选调用 BGE reranker，按 query-document 相关性分数重排；失败或超时时回退 RRF。

默认配置：

```text
RAG_RRF_K=60
RAG_RERANK_ENABLED=true
RAG_RERANK_BASE_URL=http://bge-service:81/v1
RAG_RERANK_MODEL=bge-reranker-base
RAG_RERANK_CANDIDATE_TOP_N=40
```

为什么要混合检索：

- 向量检索适合理解语义相近的问题。
- BM25 适合命中人名、电话、项目名、技术名、精确关键词。
- RRF 不直接比较 dense 和 BM25 原始分数，避免两路召回分数尺度不同导致某一路被压制。
- reranker 直接判断 query-document 相关性，适合在候选集较小时做更精细排序。
- 简历问答里，“电话是多少”“Nova-Market 是什么”“有几个项目”这类问题需要精确命中，不能只依赖向量相似度。

Milvus BM25 Function 原计划优先使用，但 Java SDK 和当前本地环境对 BM25 Function 的创建和兼容性不稳定，所以当前按计划使用本地 BM25 作为稳定兜底。

#### 6.3.4 回答生成与防幻觉

当前 RAG 不把所有问题都直接丢给大模型。对于简历事实类问题，后端做确定性回答：

- `LATEST_PROJECT`：最新项目。
- `LIST_PROJECTS`：有哪些项目。
- `COUNT_PROJECTS`：有几个项目。
- `COUNT_WORK_EXPERIENCE`：有几段工作经历。
- `CONTACT_INFO`：联系方式。
- `SKILL_SUMMARY`：技能总结。
- `GENERIC_KB_ANSWER`：普通知识库问题。

这样做的目的：

- 避免大模型把事实题答得很宽泛。
- 避免“最新项目、有哪些项目、有几段工作经历”都返回同一段相似答案。
- 对计数、排序、枚举类问题使用程序逻辑更可靠。

回答后还会做 `GroundingChecker`：

- 如果答案没有来源依据，则返回“不知道”。
- 如果问题知识库没有命中，也返回“不知道”。
- 这样可以降低幻觉。

### 6.4 MySQL 持久化

当前 RAG 数据默认写入 MySQL，而不是只存在内存或本地 JSON。

Spring Boot 数据库配置在：

```text
rag-service/src/main/resources/application.yml
```

Docker Compose 中通过标准 Spring Boot 环境变量注入：

```text
SPRING_DATASOURCE_URL
SPRING_DATASOURCE_USERNAME
SPRING_DATASOURCE_PASSWORD
SPRING_DATASOURCE_DRIVER_CLASS_NAME
```

主要表：

| 表 | 作用 |
| --- | --- |
| `rag_document` | 保存文档元数据，例如文档名、类型、切片数、创建时间 |
| `knowledge_chunk` | 保存每个切片的正文、section、tags、tokenCount、vectorId 等 |
| `rag_eval_dataset` | 保存 RAG 评测数据集 |
| `rag_eval_question` | 保存评测问题、期望 chunk、答案关键词 |

重启后知识库不会丢失的原因：

1. 文档和 chunk 元数据写入 MySQL。
2. MySQL 使用 docker volume `mysql-data`。
3. 服务启动时从 MySQL 恢复文档和 chunk。
4. Milvus 使用 docker volume `milvus-data` 保存向量数据。
5. BM25 是本地内存索引，但服务启动时会根据 MySQL 中的 chunk 自动重建。

只有用户手动删除文档时，才会同步删除：

- MySQL 文档记录。
- MySQL chunk 记录。
- Milvus 向量。
- BM25 索引中的内容。

### 6.5 image-service

图片服务代码在：

```text
image-service/src/main/java/com/example/agentplatform/image/ImageApplication.java
```

接口：

```text
POST /api/images/generate
```

前端只需要输入描述文字。后端会调用 DashScope 的文生图接口，请求模型生成图片 URL。

请求中会自动带上：

- `model`：默认 `qwen-image-2.0-pro`。
- `prompt_extend=true`：让模型扩写提示词。
- `watermark=false`：关闭水印。
- `negative_prompt`：降低低质量、畸形、模糊图片概率。
- `size`：默认 `1328*1328`。

### 6.6 agent-service 与 python-agent

Agent 服务分两层：

- `agent-service`：Java Spring Boot 服务，对外提供 `/api/agents/execute`。
- `python-agent`：FastAPI 服务，真正执行简单 Agent 逻辑。

Python Agent 当前支持：

- `weather`：天气工具演示。
- `calculator`：安全数学表达式计算。
- `knowledge_search`：知识库检索工具演示。

执行模式：

- `plan_execute`：先规划多个步骤，再逐步调用工具。
- `react`：只执行一步，模拟 ReAct 的单步推理和行动。

当前 Agent 是规则型原型，还没有接入 LangGraph 或真实大模型规划。

## 7. 关键配置说明

### 7.1 模型配置

聊天模型：

```text
DEEPSEEK_API_KEY
DEEPSEEK_BASE_URL=https://api.deepseek.com
DEEPSEEK_MODEL=deepseek-chat

QWEN_API_KEY
QWEN_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
QWEN_MODEL=qwen3.6-plus
```

调用策略：

1. 优先 DeepSeek。
2. DeepSeek 失败或无 Key 时，调用 Qwen。
3. 都不可用时，返回本地 fallback 文本。

RAG embedding：

```text
RAG_EMBEDDING_PROVIDER=bge
BGE_BASE_URL=http://bge-service/v1
BGE_MODEL=bge-small-zh-v1.5
BGE_DIMENSIONS=512
RAG_RERANK_ENABLED=true
RAG_RERANK_BASE_URL=http://bge-service:81/v1
RAG_RERANK_MODEL=bge-reranker-base
```

Milvus：

```text
RAG_VECTOR_STORE=milvus
MILVUS_URI=http://milvus:19530
MILVUS_COLLECTION=agent_knowledge_chunks_bge_small_zh
```

MySQL：

```text
RAG_STORAGE=mysql
SPRING_DATASOURCE_URL=jdbc:mysql://mysql:3306/agent_platform?useUnicode=true&characterEncoding=utf8&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC
SPRING_DATASOURCE_USERNAME=root
SPRING_DATASOURCE_PASSWORD=agent_root
SPRING_DATASOURCE_DRIVER_CLASS_NAME=com.mysql.cj.jdbc.Driver
```

### 7.2 BGE 服务

当前 `bge-service` 同一个 Compose service 内启动两个进程：

```text
embedding: BAAI/bge-small-zh-v1.5, 端口 80, OpenAI 风格 /v1/embeddings
rerank:    BAAI/bge-reranker-base, 端口 81, OpenAI 风格 /v1/rerank
```

这两个模型不是同一个模型。embedding 模型负责把文本变成向量，用于 Milvus dense 召回；reranker 模型负责对 query 和候选 chunk 做交叉相关性打分，用于最终排序。两个进程共用 `bge-data` volume 缓存模型文件。

选择 bge-small-zh-v1.5 作为 embedding 的原因：

- 中文效果比英文通用小模型更适合中文知识库。
- 模型相对小，适合本地开发。
- 输出维度 512，Milvus 存储成本和计算成本低于更大的 embedding 模型。

如果换模型，需要同步调整：

- Docker Compose 中 `bge-service` 的 `BGE_EMBEDDING_MODEL` 或 `BGE_RERANK_MODEL`。
- `BGE_MODEL`。
- `RAG_RERANK_MODEL`。
- `BGE_DIMENSIONS`。
- Milvus collection 名称最好也换掉，避免新旧维度不一致。

## 8. 开发过程中遇到的问题与解决方式

| 问题 | 原因 | 解决方式 |
| --- | --- | --- |
| 项目目录从旧路径变成新路径后，一些命令找不到文件 | 项目从 `New project 2` 重命名到 `AI_agent` | 后续命令统一使用 `/Users/nickyo/Documents/AI_agent` |
| Docker 服务启动后页面未更新 | 浏览器缓存或 Nginx 仍使用旧容器 upstream | 重新 build 对应服务并重启 Nginx |
| Nginx 返回 502 | rag-service 容器重建后 IP 变化，Nginx 缓存旧 upstream | 重启 nginx 容器 |
| 本地 Maven 构建失败 | 本机 Maven 版本过低，`maven-compiler-plugin:3.13.0` 需要 Maven 3.6.3+ | 使用 Docker Maven 镜像 `maven:3.9.9-eclipse-temurin-17` 执行测试 |
| 知识库重启后丢失 | 早期版本只依赖内存或本地 JSON，不是完整持久化 | 改为 MySQL 存文档和 chunk，Milvus/MySQL 都使用 docker volume |
| 删除文档后仍能检索到旧内容 | 删除只删了文档列表，没有同步清理向量和检索索引 | 删除接口同步清理 MySQL、Milvus、本地 BM25 |
| 导入文档为空，但搜索还能搜到之前内容 | 向量库或本地索引中残留旧 chunk | 删除逻辑和 active document 过滤都补齐，只返回仍存在的 documentId |
| 简历只有 4 个切片，回答太宽泛 | 固定大窗口切片把多个事实混在一起 | 增加结构化切片，按项目、工作经历、技能、联系方式拆分 |
| “最新项目 / 有哪些项目 / 几段工作经历”回答同质化 | 全部走相似检索和通用回答，缺少意图识别和结构化事实抽取 | 增加确定性意图识别，对排序、枚举、计数类问题用程序逻辑回答 |
| 工作经历数量一开始检索不到 | topK 命中项目 chunk，但没命中工作经历 chunk | 对简历事实类问题使用全部 active chunks 做结构化抽取 |
| 标题识别误把项目名识别成 section | 旧逻辑只要包含“项目”就可能当成标题 | 标题识别改为严格匹配标题格式，并排除带日期范围的经历行 |
| MySQL 命令行中文显示成 `????` | 终端或 mysql client 字符集显示问题 | JDBC URL 使用 `useUnicode=true&characterEncoding=utf8`，API 返回中文正常 |
| 需要用 Spring Boot 配置数据库 | 早期代码倾向自己读取 DB 环境变量 | 改为 `spring.datasource.*` 管理连接配置，业务 SQL 通过 MyBatis Mapper 执行 |
| Milvus BM25 Function 不稳定 | 当前 Java SDK 和本地 Milvus BM25 Function 集成成本较高 | 按计划使用本地 Java BM25 fallback，保证稳定可用 |
| BGE 服务首次启动慢 | 镜像首次需要下载模型 | 使用更小的 `bge-small-zh-v1.5`，并挂载 `bge-data` volume 复用模型缓存 |
| PDF 导入失败 | PDF 可能是扫描件或加密文件，没有可提取文本 | 当前支持可复制文本 PDF；扫描件后续需要 OCR |
| 网络调用模型失败 | Key、模型权限、网络或 provider 服务不可用 | DeepSeek 失败降级 Qwen，文生图失败返回明确错误 |

## 9. 当前已验证的结果

已执行并通过的验证：

- `rag-service` 单元测试通过。
- Docker Compose 可以构建并启动核心服务。
- `rag-service` 可以连接 MySQL，启动时自动创建 RAG 表。
- 上传测试简历后可以生成多个结构化切片。
- 重启服务后文档仍存在，说明 MySQL 持久化生效。
- 删除文档后，文档列表、MySQL chunk、检索结果都清空。
- 固定问题集可以返回差异化回答：
  - “最新的项目是哪个？”
  - “有哪些项目？”
  - “有几个项目？”
  - “有几段工作经历？”
  - “电话是多少？”
  - “会哪些技术？”
  - “不存在的问题XYZ”

其中不存在的问题会拒答，不会编造。

## 10. 当前未完成或可继续增强的方向

| 方向 | 当前状态 | 后续建议 |
| --- | --- | --- |
| BGE reranker | 已在同一个 `bge-service` 中接入 reranker 进程 | 后续补充 rerank 延迟、超时和命中率监控 |
| 真实 SSE 流式 | 当前是模拟流式 | 改成 DeepSeek/Qwen stream API 原生转发 |
| 长期记忆向量化 | 已完成 MVP，MySQL 主存储 + Milvus 语义检索 | 后续补真实用户体系、冲突合并、审计后台 |
| LLM 会话摘要 | 当前摘要是规则拼接 | 调用模型生成高质量摘要，并保存版本 |
| Milvus BM25 Function | 当前用本地 BM25 fallback | SDK 稳定后接入 Milvus 原生 sparse 检索 |
| OCR | 暂不支持扫描件 PDF | 接入 OCR 服务或 PaddleOCR |
| 权限体系 | auth-service 是演示接口 | 加 JWT、RBAC、用户隔离 |
| 多知识库 | 当前默认 kbId 为 `default` | 增加知识库管理、用户级隔离、团队共享 |
| 前端工程化 | 当前是静态 JS | 可升级 React/Vue，增加状态管理和组件化 |
| 生产可观测性 | 日志较基础 | 加 traceId、指标、调用耗时、错误率、检索命中率 |
| 数据库迁移 | 当前代码启动时建表 | 生产建议使用 Flyway 或 Liquibase |
| 异步任务 | 文档导入同步执行 | 大文件导入建议改为队列任务 |
| 工作流 | 当前不做，后端模块已移除 | 后续确有需求时重新立项，不占当前产品范围 |

## 11. 面试可能会被问到的问题和答案

### Q1：这个项目一句话怎么介绍？

这是一个本地可一键启动的 AI Agent 平台原型，包含聊天、RAG 知识库、文生图和 Agent 执行能力；工作流当前明确不做，相关后端模块已移除。核心重点是把知识库从“简单上传检索”升级成“可持久化、可混合检索、可防幻觉、可回答结构化事实问题”的 RAG 系统，并补齐长期记忆 MVP。

### Q2：整体架构为什么拆成多个服务？

因为不同模块职责不同：

- chat-service 负责对话和上下文。
- rag-service 负责知识库。
- image-service 负责文生图。
- agent-service 负责 Agent 调用。
- python-agent 负责 Python 生态工具执行。

拆开后每个模块可以独立启动、独立扩展，也方便以后把 RAG、模型网关、Agent 执行器分别替换成更强实现。

### Q3：为什么前面还要放 Nginx？

Nginx 提供统一入口。用户只访问 `8080`，不用记每个服务端口。它同时托管前端静态文件，并把 `/api/chat`、`/api/rag`、`/api/images` 等请求转发到对应后端服务。

### Q4：RAG 的完整流程是什么？

导入阶段：文件上传、解析文本、切片、生成 embedding、写入 Milvus、写入 MySQL、重建 BM25。

查询阶段：用户提问、问题扩展、向量检索、BM25 检索、分数融合、意图识别、生成答案、检查答案是否有依据、返回答案和来源。

### Q5：为什么要用 MySQL？

Milvus 适合存向量，但不适合作为业务元数据库。文档名、chunk 内容、section、tags、评测集这些结构化数据放在 MySQL 里更容易查询、管理和持久化。重启后也能恢复知识库状态。

### Q6：为什么还要用 Milvus？

MySQL 不适合做高维向量相似度检索。Milvus 是专门的向量数据库，可以高效做 embedding 相似度搜索，适合 RAG 中根据语义召回相关内容。

### Q7：为什么用了 BGE embedding？

BGE 系列在中文语义检索上效果比较好。当前选择 `bge-small-zh-v1.5` 是因为它小、启动成本低、适合本地开发，并且 512 维向量存储和计算成本更低。

### Q8：为什么不用 Ollama？

当前需求是优先 DeepSeek，并且 DeepSeek 失败时用 Qwen。Ollama 更适合本地模型，但本项目当前选择调用云端模型 API，这样中文能力和模型质量更可控。

### Q9：DeepSeek 和 Qwen 的调用顺序是什么？

聊天模型优先调用 DeepSeek。如果 DeepSeek Key 不存在、请求失败或返回异常，再调用 Qwen。如果两者都不可用，则返回本地 fallback 文本。

### Q10：API Key 怎么管理？

通过环境变量管理，不写入代码和文档。Docker Compose 使用 `${DEEPSEEK_API_KEY:-}` 这样的方式从环境变量读取。生产环境建议使用密钥管理系统，例如 Kubernetes Secret、Vault 或云厂商 KMS。

### Q11：为什么要做结构化切片？

普通固定长度切片会把项目、工作经历、技能混在一起，导致回答不准。结构化切片会先识别“项目经历、工作经历、专业技能、联系方式”等 section，再按经历条目拆分。这样“有几个项目”“最新项目是什么”这类问题更容易准确回答。

### Q12：`RAG_CHUNK_SIZE` 越小越好吗？

不是。太小会丢上下文，比如一个项目的背景、技术栈、职责可能被拆散；太大又会让多个项目混在一起，检索不精确。更合理的方式是“结构优先，窗口兜底”：能识别 section 就按结构切，识别不了再用窗口切。

### Q13：overlap 的作用是什么？

overlap 是相邻切片之间保留一点重复内容，避免切片边界把上下文截断。比如一句话前半在上一个 chunk，后半在下一个 chunk，overlap 可以降低信息断裂。但 overlap 太大也会导致重复召回。

### Q14：为什么要混合检索？

向量检索适合语义匹配，但对电话、邮箱、项目名、技术名等精确关键词不一定稳定。BM25 适合关键词命中。当前用 RRF 融合两路 rank，避免 dense 分数和 BM25 分数尺度不一致；再用 BGE reranker 对候选 chunk 做 query-document 精排。

### Q15：BM25 是什么？

BM25 是一种经典关键词检索算法。它会根据词在文档中的出现频率、词的稀有程度、文档长度等计算相关性。简单说，就是“关键词越匹配、越稀有、文档越合适，分数越高”。

### Q16：为什么没有直接使用 Milvus BM25 Function？

升级计划里是优先使用 Milvus BM25 Function，但当前 Java SDK 和本地 Milvus 环境集成不够稳定。为了保证功能可用，先实现了本地 Java BM25 fallback。这个选择牺牲了一部分规模化能力，但提高了当前版本的稳定性。

### Q17：RAG 怎么防止幻觉？

项目做了几层控制：

1. 问题必须先检索知识库。
2. 回答必须带来源 chunk。
3. GroundingChecker 检查答案是否能在来源中找到依据。
4. 没有依据时返回“不知道”。
5. 对计数、排序、枚举类事实题不用大模型自由发挥，而是用确定性逻辑。

### Q18：为什么“最新项目”不用大模型判断？

因为这是确定性问题。只要能抽取项目开始时间和结束时间，程序排序比大模型更可靠。大模型可能会看漏、误判或生成宽泛答案，程序逻辑可以稳定返回结束时间最新的项目。

### Q19：为什么之前不同问题回答都很像？

主要原因是：

- 切片过粗，多个事实混在一个 chunk。
- 检索 topK 命中的内容差不多。
- 所有问题都走同一套通用回答逻辑。
- query rewrite 可能把短问题拼接成相似上下文。

修复方式是增加意图识别、结构化切片、确定性回答，并避免事实型短问题被错误改写。

### Q20：删除文档时怎么保证不会搜到旧内容？

删除时做四件事：

1. 从文档列表移除 document。
2. 删除 MySQL 中对应 chunk。
3. 删除 Milvus 中对应向量。
4. 重建 BM25 索引。

检索时还会根据 active documentId 过滤，避免残留向量被返回。

### Q21：重启后知识库为什么还在？

因为 MySQL 和 Milvus 都挂载了 Docker volume。服务重启时，RAG 服务会从 MySQL 加载文档和 chunk，再重建本地 BM25 索引。Milvus 的向量数据也保存在 volume 中。

### Q22：MySQL 表是怎么创建的？

当前 RAG 服务启动时会检查并创建所需表，包括 `rag_document`、`knowledge_chunk`、`rag_eval_dataset`、`rag_eval_question`。这些 SQL 由 MyBatis Mapper 承载。这是开发阶段简单方案，生产环境建议改用 Flyway 或 Liquibase 管理 schema 版本。

### Q23：为什么数据库配置要用 Spring Boot？

Spring Boot 的 `spring.datasource.*` 是标准配置方式，可以自动创建数据源和连接池。业务代码不再自己读取数据库 URL、用户名、密码，也不直接手写连接获取逻辑，而是把 SQL 放在 MyBatis Mapper 中，由 MyBatis 执行数据库访问。

### Q24：Hikari 是什么？

HikariCP 是 Spring Boot 默认常用的数据库连接池。它负责复用数据库连接，避免每次 SQL 都新建 TCP 连接，提高性能和稳定性。

### Q25：文档导入失败一般怎么排查？

先看文件类型：

- PDF 是否是扫描件。
- DOCX 是否损坏。
- 文件大小是否超过限制。
- 文本是否能被正常提取。

再看服务日志：

```bash
docker compose logs --tail=100 rag-service
```

如果是 BGE 或 Milvus 问题，再看对应容器日志。

### Q26：BGE 服务不可用时会怎样？

当前 embedding 使用 fallback 模型封装。BGE 不可用时，会回退到本地 hash embedding，保证知识库接口不整体挂掉。但本地 hash embedding 只是兜底方案，检索质量不如 BGE。

### Q27：为什么要保存 chunk 的 section、tags、metadata？

这些元数据可以帮助后续做更精准的检索和回答。例如：

- 问“电话”时优先看 `联系方式` section。
- 问“工作经历”时只统计 `工作经历` section。
- 问“项目”时只枚举 `项目经历` section。

没有元数据，系统只能把所有文本当普通段落处理，准确率会下降。

### Q28：RAG 评测集有什么用？

评测集用于固定一批问题，每次修改切片、检索、rerank、prompt 后都跑一遍，看命中率、召回率、MRR 是否变好。这样可以避免“感觉变准了”，而是用数据判断。

### Q29：当前 RAG 评测指标有哪些？

当前最小闭环包括：

- hit rate：是否命中期望 chunk 或关键词。
- recall：期望 chunk 的召回比例。
- MRR：第一个正确命中的排名倒数。

### Q30：为什么当前聊天优先从知识库回答？

这是为了符合企业知识库场景。用户导入知识库后，希望助手基于已有资料回答，而不是自由发挥。当前设计是：有知识库依据才回答；没有依据就说不知道。

### Q31：如果用户问知识库外的问题怎么办？

当前策略是回答“不知道”。这是为了防止幻觉。后续可以增加模式开关，例如“严格知识库模式”和“开放聊天模式”。

### Q32：前端为什么不保留模型配置页？

模型配置属于系统管理能力，不应该暴露给普通对话用户。当前前端只保留用户真正需要的入口：对话、知识库、文生图。模型 Key 和模型选择由后端环境变量管理。

### Q33：文生图为什么设计成对话形式？

用户只需要描述想要的图片，不需要理解模型参数。前端输入一句话，后端自动补充参数、调用图片模型并返回图片 URL，更符合普通用户使用习惯。

### Q34：Agent 服务为什么 Java 和 Python 分开？

Java 服务更适合和 Spring Boot 微服务体系集成；Python 更适合快速使用 AI/工具生态。Java 负责统一 API 和服务治理，Python 负责 Agent 执行和工具调用，二者通过 HTTP 通信。

### Q35：为什么当前删除 workflow-service？

当前产品阶段不做工作流能力，保留 `workflow-service` 会带来额外维护成本，也会让产品汇报误以为工作流是已完成能力。因此删除后端模块、Docker 服务、Nginx 路由和数据库 schema 中的 workflow 表，让系统范围更清晰：当前重点是聊天、RAG、长期记忆、文生图和 Agent 执行。

### Q36：如果要提升知识库准确率，你会从哪里优化？

优先顺序：

1. 改进切片，让 chunk 更符合文档结构。
2. 增加 reranker，对召回结果二次排序。
3. 调整 dense/BM25 权重。
4. 引入 query rewrite，但要避免污染事实型短问题。
5. 增加评测集，用数据验证改动。
6. 对特定文档类型做结构化抽取，例如简历、合同、产品文档。

### Q37：如果知识库越来越大，当前方案有什么瓶颈？

主要瓶颈：

- 本地 BM25 是内存索引，数据量大时启动重建会慢。
- MySQL 当前是 replace 全量保存，不适合大规模增量更新。
- 文档导入是同步执行，大文件会阻塞请求。
- 单个 rag-service 实例内存中保存 chunk，不适合海量知识库。

优化方向：

- BM25 改为 Elasticsearch、OpenSearch 或 Milvus sparse 检索。
- chunk 持久化改为增量写入。
- 文档导入走消息队列异步任务。
- RAG 服务无状态化，检索状态全部放外部存储。

### Q38：如果让你生产化这个项目，最先做什么？

最先做：

- 密钥管理，不允许明文 Key。
- 用户和知识库隔离。
- 数据库迁移工具。
- 日志、traceId、监控指标。
- 异步导入和任务状态。
- 真实模型流式输出。
- RAG 评测自动化。

### Q39：怎么解释“不要回答不知道以外的内容”？

这是严格 RAG 模式。企业知识库场景更怕编造，宁可少答也不能乱答。因此当知识库没有依据时，应该明确说“不知道”，而不是用模型常识补答案。

### Q40：这个项目你最核心的技术亮点是什么？

核心亮点是把 RAG 从简单 demo 升级成更可靠的知识库问答链路：

- MySQL + Milvus 持久化。
- BGE embedding。
- 结构化切片。
- Dense + BM25 混合检索。
- 简历事实题确定性回答。
- 删除和重启后的数据一致性。
- Grounding 检查和无依据拒答。
- 评测数据集最小闭环。

## 12. 推荐面试表述

可以这样介绍：

> 我做的是一个本地可一键启动的 AI Agent 平台，包含聊天、知识库 RAG、长期记忆、文生图和 Agent 执行。当前产品阶段不做工作流，所以我删除了 workflow 后端模块和相关路由配置。项目最核心的是 RAG 升级：我把知识库从内存/JSON 改成 MySQL 持久化，向量放 Milvus，embedding 用 bge-small-zh-v1.5，同时做了结构化切片和 BM25 混合检索。针对简历类知识库，我没有完全依赖大模型，而是对“最新项目、有哪些项目、几段工作经历、联系方式、技能”等事实题做了确定性抽取和回答，最后再做 grounding check，没依据就拒答。长期记忆则使用 MySQL 主存储和 Milvus 语义检索，让新会话也能召回用户偏好和项目背景。

如果被问“这个项目还不是生产级怎么办”，可以回答：

> 当前是本地可运行的工程原型，已经验证了核心链路，但生产化还需要补齐权限、多租户、异步导入、可观测性、真实流式输出、模型调用计费、RAG 自动评测和更强 reranker。这些我在设计上已经预留了接口和模块边界。

## 13. 常用调试命令

```bash
# 查看服务状态
cd /Users/nickyo/Documents/AI_agent/docker
docker compose ps

# 查看 RAG 日志
docker compose logs --tail=100 rag-service

# 查看聊天服务日志
docker compose logs --tail=100 chat-service

# 查看文档列表
curl http://127.0.0.1:8080/api/rag/documents

# RAG 提问
curl -X POST http://127.0.0.1:8080/api/rag/query \
  -H "Content-Type: application/json" \
  -d '{"question":"最新的项目是哪个？","topK":5}'

# 运行 rag-service 测试
cd /Users/nickyo/Documents/AI_agent
docker run --rm \
  -v /Users/nickyo/Documents/AI_agent:/workspace \
  -w /workspace \
  maven:3.9.9-eclipse-temurin-17 \
  mvn -pl rag-service -am test
```

## 14. 结论

当前项目已经完成了一个可以本地运行、可以演示完整 AI Agent 平台能力的版本。最有价值的部分是 RAG 链路从“简单检索 demo”升级为“可持久化、可结构化切片、可混合检索、可确定性回答事实题、可拒绝无依据问题”的知识库系统。

后续如果继续迭代，建议优先补齐：

1. BGE reranker。
2. 真实 SSE 流式输出。
3. 用户级知识库隔离。
4. 异步导入任务。
5. RAG 自动评测看板。
6. OCR 和更多文档类型。
7. 生产级密钥、权限、日志和监控。
