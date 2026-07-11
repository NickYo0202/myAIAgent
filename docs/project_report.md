# AI Agent 项目阶段汇报

更新时间：2026-07-08
当前分支：`codex/user-auth-foundation`

## 0. 当前开发约定

- Maven 构建优先使用国内阿里云 Maven 镜像，减少依赖下载失败和下载过慢的问题；项目已提供 `docker/maven-settings-aliyun.xml`。
- Maven 打包默认跳过测试，命令示例：`mvn -s docker/maven-settings-aliyun.xml -Dmaven.test.skip=true package`。
- Spring Boot 项目连接 MySQL 时，业务持久层优先使用 MyBatis Mapper，不再新增原生 JDBC / `JdbcTemplate` 持久层代码。
- 数据库连接参数仍通过 Spring Boot 的 `spring.datasource.*` 配置管理，不把连接串、密码、API Key 等敏感信息写入代码。

## 0.1 迭代升级日志

### 2026-05-30：RAG RRF + BGE rerank 升级

- 保留 Milvus dense 召回和本地 BM25 召回，不切换为 Milvus BM25 Function。
- 新增 RRF 融合，默认 `RAG_RRF_K=60`，按 dense rank 与 BM25 rank 合并同一个 chunk。
- RRF 阶段不复用旧 `RAG_MIN_SCORE=0.65` 过滤，避免 RRF 分数过小导致候选被清空。
- 保留 `vectorScore`、`keywordScore` 字段；`rerankScore` 在第一阶段表示 RRF 分数，在精排成功后表示 reranker 分数。
- 改造现有 `bge-service`，同一个 Compose service 内同时运行 embedding 和 rerank 进程：embedding 使用 `BAAI/bge-small-zh-v1.5`，rerank 使用 `BAAI/bge-reranker-base`。
- 新增 RAG reranker client，默认请求 `http://bge-service:81/v1/rerank`，成功时按 reranker score 返回，失败、超时或关闭时 fail-open 回退 RRF。
- retrieve result cache key 增加 fusion mode、`RAG_RRF_K`、reranker enabled 和 reranker model，避免旧 weighted 排序缓存与新 RRF/rerank 缓存混用。
- 恢复前端使用的 RAG API 路由，包括文档列表、上传、删除、retrieve、rerank、compress、query 和评测接口。
- 调整 Nginx 通过 Docker 内置 DNS 动态解析上游服务名，避免服务重建后继续代理到旧容器 IP。

### 2026-05-16：长期记忆 MVP 与 MyBatis 持久化

- 长期记忆使用 MySQL 主存储、Milvus 向量检索和 BGE embedding。
- 支持长期记忆列表、保存、搜索、删除、清空和基础设置。
- 对话前召回相关长期记忆，对话后异步抽取可沉淀记忆。
- RAG 文档和 chunk 元数据迁移到 MySQL，通过 MyBatis Mapper 访问。
- 服务重启后从 MySQL 恢复知识库元数据，并重建本地 BM25 索引。

## 1. 项目定位

本项目是一个本地可一键启动的企业级 AI Agent 平台第一版，目标是打通企业知识库问答、跨会话个性化记忆和多模型应用编排的核心链路，并完成单租户多用户 JWT 鉴权基础设施，包括：

- 多轮对话
- 知识库 RAG 问答，包含 Milvus dense、本地 BM25、RRF 融合和 BGE rerank 精排
- 长期记忆，包含 MySQL 主存储、Milvus 语义检索和基础管理 UI
- 文生图
- OpenAI-compatible Function Calling v1
- 多模型调用与失败降级
- 本地 Docker Compose 完整部署

当前 RAG 和长期记忆数据都依赖 Docker volume 持久化；只要不手动删除 MySQL/Milvus/Redis 等 volume，重启容器后已导入知识库和长期记忆仍可恢复。

当前阶段已经明确不做工作流功能，后端 `workflow-service`、Nginx 路由、Docker 服务和数据库 schema 中的 workflow 表已移除，避免产品范围不清晰。

## 2. 当前已完成能力

### 2.1 本地完整服务架构与鉴权边界

已完成多模块 Spring Boot 工程和 Docker Compose 本地部署。

当前主要后端模块包括：

| 模块 | 作用 |
| --- | --- |
| `gateway-service` | API 网关入口 |
| `auth-service` | 用户注册、登录、JWT、refresh session、当前用户资料 |
| `chat-service` | 对话、RAG 接入、长期记忆接入、按 JWT 用户隔离会话 |
| `rag-service` | 知识库导入、切片、检索、回答、评测，按 JWT 用户隔离数据 |
| `agent-service` | 对外 Agent API、JWT 鉴权与审计边界、流式 Agent 代理、工具调用历史 |
| `prompt-service` | Prompt 模板管理、渲染与调用日志，按 JWT 用户隔离 |
| `model-service` | 模型列表与场景路由 |
| `image-service` | 文生图接口 |
| `python-agent` | Python Agent 内部执行器、Tool Registry、工具执行，仅供 `agent-service` 通过 Docker 内网访问 |

基础设施包括：

- MySQL
- Redis
- MinIO
- Milvus
- BGE embedding/rerank 服务
- Nginx

当前认证边界已经覆盖 Auth、Chat、Memory、Agent、RAG、Prompt、Image、Model 服务入口。除 `/api/auth/register`、`/api/auth/login`、`/api/auth/refresh`、`/api/auth/logout` 外，业务接口默认要求 `Authorization: Bearer <accessToken>`；缺失、非法或过期 token 返回 `401`，普通用户访问 `/api/admin/**` 返回 `403`。业务服务统一以 JWT 解析出的 `CurrentUser` 作为可信用户身份，不信任前端或普通业务请求体中的 `userId`。Python Agent 在 Docker Compose 中不再通过宿主机端口或 Nginx 公开暴露，仅作为 `agent-service` 背后的内部执行服务存在。

### 2.2 对话能力

已完成基础对话接口：

- `POST /api/chat/send`
- `POST /api/chat/stream`

当前对话链路特点：

- 聊天请求会优先调用 RAG 知识库。
- 知识库有依据时，返回知识库答案和来源。
- 知识库无依据时，返回“不知道”类拒答，避免模型自由编造。
- 每条消息支持时间展示。
- 当前 SSE 已接入 DeepSeek/Qwen 原生 stream，按 token 增量返回；断线 replay buffer 使用 Redis Stream，Redis 不可用时单实例回退进程内 buffer。

### 2.3 多模型调用

已完成聊天模型调用策略：

- 优先调用 DeepSeek。
- DeepSeek 请求失败时降级调用 Qwen。
- 两个外部模型都不可用时返回本地 fallback。

模型配置已从前端移除，不再让普通用户在页面配置模型，模型选择和 Key 由后端配置管理。

### 2.4 知识库 RAG

RAG 是当前项目完成度最高、最核心的部分。

已完成能力：

- 文件上传导入知识库。
- 支持 PDF、DOCX、TXT、Markdown 等文档解析。
- 文档切片。
- BGE embedding 向量化。
- Milvus 向量存储和向量检索。
- 本地 BM25 关键词检索。
- Dense 向量检索 + BM25 混合召回。
- RRF 融合 dense rank 和 BM25 rank，避免两路分数尺度不一致。
- BGE reranker 精排 RRF topN 候选；失败、超时或关闭时 fail-open 回退 RRF。
- MySQL 持久化文档和 chunk 元数据。
- 删除文档时同步删除 MySQL 记录、Milvus 向量和本地索引。
- 服务重启后从 MySQL 恢复文档和 chunk，并重建本地 BM25 索引。
- RAG 回答带来源。
- 无依据问题拒答。

当前 RAG 主要使用：

| 组件 | 用途 |
| --- | --- |
| MySQL | 保存文档、chunk、评测数据等结构化数据 |
| Milvus | 保存 embedding 向量 |
| BGE small zh | 生成中文 embedding |
| BGE reranker base | 对 query-document 候选做精排 |
| 本地 BM25 | 关键词召回兜底 |
| DeepSeek/Qwen | 可选用于 LLM 模式回答 |

说明：embedding 模型和 reranker 模型不是同一个模型。Docker Compose 中仍只有一个 `bge-service`，容器内部同时启动 embedding 进程和 rerank 进程，分别服务于 `http://bge-service/v1` 与 `http://bge-service:81/v1/rerank`，并复用 `bge-data` volume 缓存模型。

### 2.5 简历类知识库确定性回答

针对“回答同质化、事实题不准确”的问题，已增加确定性意图识别和回答逻辑。

支持的典型问题包括：

- 最新的项目是哪个？
- 有哪些项目？
- 有几个项目？
- 有几段工作经历？
- 电话是多少？
- 会哪些技术？
- 不存在的问题 XYZ

实现思路：

- 先识别问题意图。
- 对项目经历、工作经历、技能、联系方式等内容做结构化抽取。
- 对计数、排序、枚举类问题使用程序逻辑回答。
- 不让大模型自由判断“最新项目”“几个项目”这类确定性事实。

这样可以减少同质化回答和大模型幻觉。

### 2.6 长期记忆 Memory 2.0

当前分支在长期记忆 MVP 基础上补齐了 Memory 2.0 工程闭环。

已完成能力：

- MySQL 作为长期记忆主存储。
- Milvus 保存长期记忆向量。
- BGE 生成记忆 embedding。
- 对话前根据用户问题召回相关记忆。
- 对话后从用户输入中抽取可保存记忆。
- 支持记忆去重、相似记忆合并、更具体记忆替换和冲突处理。
- 支持 `ACTIVE`、`DECAY`、`EXPIRED`、`DELETED` 生命周期状态。
- 支持记忆指标、生命周期清理、操作日志查询。
- 支持长期记忆管理 UI 展示状态、重要度、置信度、访问次数、过期时间和日志。
- 支持记忆列表、保存、搜索、删除、清空、设置、metrics、lifecycle、logs 等接口。

当前长期记忆已经覆盖“记得住、搜得到、用得上、可治理”的工程闭环；并且已经按 JWT 用户身份完成隔离。生产化仍需要补更完整的审计后台、管理员控制台和配额治理。

### 2.7 文生图

已完成文生图入口。

产品形态：

- 前端只保留描述输入。
- 用户输入想生成的图片描述。
- 后端调用 DashScope / Qwen 图像生成接口。
- 返回图片结果。

当前没有在前端暴露复杂模型参数，符合普通用户的使用方式。

### 2.8 前端页面与用户态

已完成最小可用前端。

当前主要页面：

- 登录 / 注册
- 对话
- 知识库
- 文生图
- 长期记忆管理
- Prompt 管理
- RAG 评测

已移除：

- 模型配置导航
- 工作流导航

原因是模型配置属于系统管理能力，不适合普通用户直接操作；工作流当前阶段明确不做。

## 3. 当前未完成或后续增强项

### 3.1 真实 SSE 流式输出

当前 `POST /api/chat/stream` 已接入 DeepSeek/Qwen 原生 stream API，支持 token 级 SSE、停止生成、基础 metrics 和 Redis Stream replay。

后续增强方向：

- 将 replay buffer 从单 Redis 实例扩展到生产级 Redis 高可用。
- 增加更完整的流式调用观测、限流和告警。

### 3.2 用户体系后续生产化

当前单租户多用户 JWT 鉴权、业务接口用户隔离和管理员路径拦截已经落地，但仍不是完整生产化方案。

后续需要补齐：

- 更完整的审计 UI 和管理员控制台。
- 配额、限流和资源治理。
- SSO / OIDC 集成。
- 如果从 Bearer Token 切换到 Cookie，会话和 CSRF 策略需要单独设计。
- 浏览器端全链路 E2E 自动化。
- 多租户 / 团队共享模型与权限继承。

### 3.3 多知识库管理

当前知识库默认以 `default` 为主。

后续需要支持：

- 创建多个知识库。
- 文档归属到指定知识库。
- 不同用户/团队知识库隔离。
- 知识库权限共享。

### 3.4 异步文档导入

当前文档导入适合本地演示。

生产场景需要：

- 大文件异步解析。
- 导入进度条。
- 导入失败重试。
- 文档解析任务队列。
- 后台任务状态查询。

### 3.5 RAG reranker 可观测与治理

当前已经接入 BGE reranker，并且没有新增独立 reranker 服务，而是在同一个 `bge-service` 容器内同时承载 embedding 与 rerank 两个进程。

后续可增强：

- reranker 调用耗时、成功率、失败原因统计。
- reranker 超时、失败、回退 RRF 的可观测日志。
- reranker 请求限流和熔断配置。
- RRF 与 reranker 对照评测看板。

### 3.6 Milvus BM25 Function

升级文档中提到优先尝试 Milvus BM25 Function。

当前由于 Java SDK 和本地 Milvus BM25 Function 集成稳定性不足，实际采用本地 Java BM25 兜底。

后续 SDK 和环境稳定后，可以切换为 Milvus 原生 sparse 检索。

### 3.7 RAG 自动评测看板

当前已经补齐 RAG Evaluation Center 工程闭环。

已完成能力：

- 评测集上传和单条问题样本增删改查。
- 评测运行记录、明细、趋势和两次运行对比。
- 阈值达标判断、失败原因和诊断摘要。
- 正式评测 50 条样本约束；调试小样本运行标记 `sampleSizeWarning`。
- 前端 RAG 评测页面展示指标、诊断、趋势、对比和样本管理入口。

### 3.8 模型网关生产化

当前 DeepSeek/Qwen 调用能满足演示，但不是生产级模型网关。

后续需要：

- 统一模型调用日志。
- 请求耗时统计。
- token 用量统计。
- 失败重试。
- 熔断降级。
- 多 provider 配额管理。

### 3.9 工作流能力

当前阶段不做工作流。

已完成移除：

- 删除 `workflow-service` 后端模块。
- 删除 Docker Compose 中的 workflow 服务。
- 删除 Nginx `/api/workflows/` 路由。
- 删除数据库 schema 中的 workflow 表。
- 更新 README 和技术文档。

后续如确实需要工作流，应重新立项，不建议在当前 RAG/记忆主线里混入。

## 4. 产品文档要求完成度对照

| 功能方向 | 当前状态 | 说明 |
| --- | --- | --- |
| AI 对话 | 已完成 MVP | 支持普通对话、RAG 优先回答、消息时间 |
| 知识库导入 | 已完成核心能力 | 支持文件上传、解析、切片、持久化 |
| 知识库检索 | 已完成核心能力 | Milvus dense + 本地 BM25 + RRF 融合 |
| 知识库精排 | 已完成核心能力 | 同一 `bge-service` 内提供 BGE reranker，失败回退 RRF |
| 知识库回答 | 已完成核心能力 | 支持来源、拒答、事实题确定性回答 |
| 文档删除 | 已完成 | 同步删除 MySQL、Milvus、本地索引 |
| 知识库持久化 | 已完成 | MySQL + Milvus volume |
| 长期记忆 | 已完成工程闭环 | MySQL 主存储 + Milvus 语义检索 + 合并/冲突/生命周期/指标 |
| 文生图 | 已完成 MVP | 文本输入，后端请求图像模型 |
| 多模型降级 | 已完成 MVP | DeepSeek 优先，失败走 Qwen |
| 模型前端配置 | 已取消 | 不暴露给普通用户 |
| 工作流 | 已取消 | 当前阶段明确不做，后端已移除 |
| 真实流式输出 | 已完成 | DeepSeek/Qwen 原生 stream + Redis Stream replay |
| 单租户多用户鉴权 | 已完成第一版 | Auth/Chat/Memory/Agent/RAG/Prompt/Image/Model 已按 JWT 用户隔离 |
| 多租户/团队共享 | 未完成 | 当前明确不在这一版范围内 |
| RAG 自动评测看板 | 已完成工程闭环 | 阈值、诊断、趋势、对比、样本管理和前端展示 |
| 生产级模型网关 | 未完成 | 需要补计费、监控、熔断、重试 |

## 5. 技术实现重点

### 5.1 RAG 为什么更准确

当前不是简单把问题直接丢给大模型，而是先走知识库检索。

流程简化如下：

1. 用户提问。
2. Chat 服务调用 RAG。
3. RAG 对问题做意图识别。
4. BGE 生成 query embedding。
5. Milvus 做向量召回。
6. BM25 做关键词召回。
7. 使用 RRF 按 rank 融合召回结果，保留 `vectorScore`、`keywordScore` 和第一阶段 `rerankScore`。
8. 取 RRF topN 候选调用 BGE reranker 精排，失败时回退 RRF 排序。
9. 对结构化事实题走确定性回答。
10. 普通知识库问题根据检索 chunk 生成回答。
11. grounding check 判断是否有依据。
12. 有依据返回答案和来源，无依据拒答。

### 5.2 为什么要 MySQL + Milvus

Milvus 适合存向量，但不适合当业务数据库。

因此当前设计是：

- MySQL 保存文档、chunk、评测集、长期记忆等业务数据。
- Milvus 保存向量。
- 服务重启时从 MySQL 恢复业务数据，再重建本地索引。

这样重启后知识库不会丢失，删除文档时也能准确清理关联数据。

### 5.3 为什么长期记忆要单独存

RAG 知识库解决的是“用户上传资料里的知识”。

长期记忆解决的是“用户在对话中表达出来的偏好、背景、习惯和项目上下文”。

两者用途不同：

| 类型 | 来源 | 作用 |
| --- | --- | --- |
| 知识库 | 用户上传文档 | 回答文档相关问题 |
| 长期记忆 | 用户对话内容 | 跨会话记住用户偏好和背景 |

## 6. 已验证内容

本次文档/Schema 同步任务仅执行文档一致性校验，不宣称浏览器手工验证、Docker 全量联调或新的后端集成验证。

## 7. 当前风险和限制

| 风险/限制 | 影响 | 建议 |
| --- | --- | --- |
| 当前仍是单租户第一版 | 不适合直接生产部署 | 补审计、配额、监控、日志、CI/CD |
| SSE replay 依赖 Redis | Redis 异常时跨实例 replay 不可用 | 单实例回退进程内 buffer，生产建议使用高可用 Redis |
| RAG reranker 可观测不足 | 出现精排失败时排查成本较高 | 补调用日志、指标、熔断和评测对照 |
| 多租户/团队共享未实现 | 暂不支持团队空间、共享知识库和租户级治理 | 单独设计租户模型、共享策略和管理员工具 |
| 长期记忆生产化不足 | 已有冲突、合并、过期和指标，但仍缺审计 UI 和治理后台 | 增加权限、审计和多租户治理 |
| 文档导入同步处理 | 大文件体验差 | 改为异步任务 |

## 8. 阶段结论

当前项目已经完成一个可本地演示、具备第一版单租户多用户鉴权基础的 AI Agent 平台。

最核心的成果是：

- 搭建了完整的多服务工程结构。
- 完成了本地一键启动依赖。
- 完成了第一版用户注册、登录、JWT、refresh session，以及业务服务入口鉴权。
- 把 RAG 从简单 demo 升级为 MySQL + Milvus + BGE embedding + 本地 BM25 + RRF + BGE reranker 的持久化混合检索系统。
- 解决了知识库重启丢失、删除后仍能检索到旧内容、回答同质化等关键问题。
- 增加了 Memory 2.0，让对话可以跨会话召回用户偏好和上下文，并支持合并、冲突处理、生命周期和指标。
- 补齐了 RAG Evaluation Center，可以用阈值、诊断、趋势和对比验证 RAG 改动。
- 明确收缩产品范围，移除了当前不做的 workflow 后端能力。

后续优先级建议：

1. 增强真实 SSE 流式输出的生产级观测、限流和高可用 replay。
2. 补审计 UI、管理员控制台、配额与 SSO/OIDC。
3. 补异步文档导入。
4. 对 RRF/reranker 链路做更细的可观测、限流和熔断。
5. 对模型网关做日志、监控、重试、计费能力。
