# 企业级 AI Agent 平台升级补充技术文档

## 文档定位

本文档用于在已有《企业级 AI Agent 平台》基础上，继续升级以下核心能力：

1. 知识库命中率提升
2. 防止 AI 幻觉
3. 多轮对话实现
4. 超长上下文记忆
5. RAG 评估与可观测性
6. Codex 开发任务拆分

本文档可直接交给 Codex，用于对现有 Agent 项目进行二次开发。

---

# 1. 升级目标

## 1.1 背景

当前 Agent 平台已经具备基础能力：

- AI 对话
- RAG 知识库
- Agent Tool Calling
- 工作流
- 文生图
- 多模型接入
- 本地化部署

但基础 RAG 和普通多轮对话存在以下问题：

- 文档命中率不稳定
- 知识库问答容易答非所问
- 检索结果不相关时，模型仍然强行回答
- 多轮对话中的“这个、那个、继续”等指代问题处理不好
- 对话变长后，上下文容易超出模型限制
- 历史对话全部塞入 Prompt，成本高、效果差
- 缺少知识库检索效果评估体系

因此，本次升级重点围绕：

- Retrieval Optimization
- Grounded Generation
- Conversation Memory
- Long Context Memory
- RAG Evaluation

进行系统增强。

---

# 2. 总体升级架构

## 2.1 升级后请求链路

```text
用户输入
  ↓
Chat Service
  ↓
Memory Manager
  ↓
Query Rewrite
  ↓
RAG Retriever
  ↓
Hybrid Search
  ↓
Reranker
  ↓
Context Compressor
  ↓
Prompt Builder
  ↓
LLM / Agent Executor
  ↓
Answer Grounding Checker
  ↓
SSE 流式返回
  ↓
Message Store
  ↓
Memory Updater
```

---

## 2.2 核心模块职责

| 模块 | 作用 |
|---|---|
| Memory Manager | 管理短期记忆、中期摘要、长期记忆 |
| Query Rewrite | 将多轮对话中的模糊问题改写成独立问题 |
| RAG Retriever | 执行知识库检索 |
| Hybrid Search | 向量检索 + 关键词检索 |
| Reranker | 对召回 Chunk 进行重排序 |
| Context Compressor | 对检索上下文进行压缩 |
| Prompt Builder | 统一构建最终 Prompt |
| Answer Grounding Checker | 判断回答是否被知识库上下文支持 |
| Memory Updater | 更新会话摘要和长期记忆 |

---

# 3. 知识库命中率提升方案

## 3.1 问题分析

基础 RAG 命中率低的常见原因：

1. 文档切片不合理
2. Chunk 缺少标题、章节、来源等元数据
3. 只使用向量检索，无法处理字段名、接口名、错误码等精确查询
4. 用户问题过短，缺少上下文
5. 召回结果没有二次排序
6. TopK 结果中存在大量噪声
7. 没有知识库检索评估集

---

# 3.2 文档切片升级

## 3.2.1 切片原则

文档切片优先按语义结构拆分，而不是直接按固定长度切分。

推荐优先级：

```text
一级标题
  ↓
二级标题
  ↓
段落
  ↓
列表
  ↓
表格
  ↓
代码块
  ↓
Token 长度限制
```

---

## 3.2.2 推荐参数

| 参数 | 推荐值 |
|---|---|
| chunk_size | 500 ~ 800 tokens |
| chunk_overlap | 80 ~ 120 tokens |
| max_chunk_size | 1000 tokens |
| min_chunk_size | 100 tokens |

---

## 3.2.3 Chunk 数据结构

```json
{
  "chunkId": "chunk_10001",
  "docId": 1001,
  "kbId": 10,
  "title": "Redis 大 Key 治理方案",
  "section": "3.2 Hash 类型大 Key 拆分",
  "content": "对于 Hash 类型的大 Key，可以按照用户ID、业务类型或时间维度进行拆分...",
  "summary": "介绍 Hash 类型大 Key 的拆分方式",
  "tags": ["Redis", "大Key", "性能优化"],
  "source": "redis_bigkey_solution.pdf",
  "page": 12,
  "chunkIndex": 8
}
```

---

## 3.2.4 Metadata 设计

每个 Chunk 必须携带以下元数据：

| 字段 | 说明 |
|---|---|
| kbId | 知识库 ID |
| docId | 文档 ID |
| title | 文档标题 |
| section | 所属章节 |
| source | 来源文件 |
| page | 页码 |
| tags | 标签 |
| chunkIndex | 切片序号 |
| tokenCount | Token 数量 |
| createTime | 创建时间 |

---

# 3.3 Hybrid Search 混合检索

## 3.3.1 背景

单纯向量检索擅长语义相似问题，例如：

```text
怎么提高接口性能
≈
接口优化有哪些方法
```

但对以下问题效果不稳定：

```text
订单表 status_code 字段是什么意思？
ERR_1001 是什么错误？
/api/order/create 接口怎么用？
```

这类问题需要关键词检索。

因此需要引入：

```text
Dense Vector Search + Sparse BM25 Search
```

也就是：

```text
向量语义检索 + BM25 关键词检索
```

---

## 3.3.2 检索流程

```text
用户问题
  ↓
Query Rewrite
  ↓
Embedding 向量化
  ↓
向量检索 TopN
  ↓
BM25 检索 TopN
  ↓
结果合并
  ↓
去重
  ↓
Rerank
  ↓
返回 TopK
```

---

## 3.3.3 推荐参数

| 参数 | 推荐值 |
|---|---|
| vectorTopN | 20 |
| bm25TopN | 20 |
| rerankTopK | 5 |
| minScore | 0.65 |

---

## 3.3.4 Java 接口设计

```java
public interface RetrieverService {

    List<ChunkHit> retrieve(RetrieveRequest request);

}
```

```java
@Data
public class RetrieveRequest {
    private Long userId;
    private Long kbId;
    private Long sessionId;
    private String originalQuery;
    private String rewrittenQuery;
    private Integer vectorTopN;
    private Integer keywordTopN;
    private Integer finalTopK;
}
```

```java
@Data
public class ChunkHit {
    private Long chunkId;
    private Long docId;
    private String content;
    private String source;
    private String section;
    private Integer page;
    private Double vectorScore;
    private Double keywordScore;
    private Double rerankScore;
}
```

---

# 3.4 Query Rewrite 查询改写

## 3.4.1 解决的问题

多轮对话中用户经常这样问：

```text
这个怎么配置？
那怎么处理？
还有别的方法吗？
它有什么风险？
```

这些问题不能直接用于知识库检索。

需要结合历史上下文改写成完整问题。

---

## 3.4.2 示例

历史上下文：

```text
用户正在询问 Milvus 向量数据库的 Docker 部署。
```

用户当前问题：

```text
这个怎么配置？
```

改写后：

```text
Milvus 向量数据库在 Docker Compose 中如何配置？
```

---

## 3.4.3 Query Rewrite Prompt

```text
你是一个查询改写助手。

你的任务是根据历史对话，将用户当前问题改写成一个语义完整、可以独立检索知识库的问题。

要求：
1. 保留用户真实意图
2. 补全“这个、那个、它、继续”等指代
3. 不要添加历史对话中不存在的信息
4. 如果当前问题已经完整，直接返回原问题
5. 只输出改写后的问题，不要输出解释

历史对话：
{recent_messages}

当前问题：
{user_query}
```

---

## 3.4.4 接口设计

```http
POST /api/query/rewrite
```

请求：

```json
{
  "sessionId": 1001,
  "userQuery": "这个怎么配置？"
}
```

响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "rewrittenQuery": "Milvus 向量数据库在 Docker Compose 中如何配置？"
  }
}
```

---

# 3.5 Rerank 重排序

## 3.5.1 作用

向量库负责粗召回，Rerank 负责精排。

```text
向量检索 Top20
+
BM25 检索 Top20
  ↓
Reranker
  ↓
最终 Top5
```

---

## 3.5.2 推荐模型

本地部署推荐：

```text
bge-reranker-large
bge-reranker-base
```

---

## 3.5.3 Rerank 输入

```json
{
  "query": "Redis Hash 类型大 Key 如何拆分？",
  "documents": [
    "Redis 大 Key 可以通过拆分、异步删除等方式处理...",
    "Hash 类型大 Key 可以按照业务维度拆分..."
  ]
}
```

---

## 3.5.4 Rerank 输出

```json
[
  {
    "chunkId": 1002,
    "score": 0.91
  },
  {
    "chunkId": 1001,
    "score": 0.77
  }
]
```

---

# 3.6 Context Compressor 上下文压缩

## 3.6.1 作用

检索返回的 Chunk 可能较长，直接塞入 Prompt 会浪费上下文窗口。

需要对 Chunk 进行压缩：

- 删除无关段落
- 保留和问题相关的句子
- 合并重复内容
- 保留来源信息

---

## 3.6.2 压缩 Prompt

```text
你是一个知识库上下文压缩助手。

请从以下文档片段中提取和用户问题最相关的内容。
要求：
1. 不要添加原文中不存在的信息
2. 保留关键结论、步骤、限制条件
3. 保留来源文档和页码
4. 删除无关内容

用户问题：
{query}

文档片段：
{chunks}
```

---

# 4. 防止 AI 幻觉方案

## 4.1 幻觉来源

企业知识库问答中，常见幻觉包括：

1. 知识库没有内容时，模型编造答案
2. 检索结果不相关，但模型强行回答
3. 模型把通用知识当成企业内部规则
4. 回答没有引用来源，无法验证
5. Tool 返回失败后，模型伪造工具结果

---

# 4.2 Grounded Generation 约束生成

## 4.2.1 System Prompt

```text
你是企业知识库 AI 助手。

你必须严格根据【知识库上下文】回答问题。

规则：
1. 如果知识库上下文中没有答案，必须回答：“根据当前知识库资料，暂未查询到相关信息。”
2. 不允许编造制度、流程、接口、字段、价格、数据或结论。
3. 回答中必须引用来源文档名称、章节或页码。
4. 如果多个文档存在冲突，需要明确指出冲突来源。
5. 不要使用知识库外的内容补充企业内部规则。
```

---

## 4.2.2 RAG Prompt 模板

```text
【系统角色】
你是企业知识库 AI 助手，只能根据给定资料回答。

【会话摘要】
{conversation_summary}

【长期记忆】
{long_term_memory}

【知识库上下文】
{retrieved_context}

【最近对话】
{recent_messages}

【用户当前问题】
{user_query}

【回答要求】
1. 优先直接回答问题
2. 必须标注来源
3. 没有依据时明确说明未查询到
4. 不要编造
```

---

# 4.3 相似度阈值控制

## 4.3.1 策略

如果最终 TopK 的最高分低于阈值，不进入 LLM 生成，直接返回低置信提示。

```text
if maxScore < minScore:
    return "根据当前知识库资料，暂未查询到足够相关的信息。"
```

---

## 4.3.2 推荐阈值

| 场景 | 阈值 |
|---|---|
| 普通知识问答 | 0.65 |
| 企业制度类 | 0.75 |
| 合同/财务/法务类 | 0.8 |
| 代码/接口文档 | 0.7 |

---

# 4.4 引用来源

## 4.4.1 回答格式

```text
根据《Redis 大 Key 治理方案》第 3.2 节，Hash 类型大 Key 可以按照业务维度、用户维度或时间维度进行拆分。

来源：
1. redis_bigkey_solution.pdf，第 12 页，3.2 Hash 类型大 Key 拆分
```

---

## 4.4.2 Source 数据结构

```json
{
  "docId": 1001,
  "fileName": "redis_bigkey_solution.pdf",
  "section": "3.2 Hash 类型大 Key 拆分",
  "page": 12,
  "chunkId": 10008
}
```

---

# 4.5 Answer Grounding Checker

## 4.5.1 作用

生成答案后，再做一次校验：

```text
答案是否完全被知识库上下文支持？
```

如果不支持，则：

- 重新生成
- 删除无依据内容
- 或返回拒答

---

## 4.5.2 校验 Prompt

```text
你是答案事实性校验器。

请判断【AI回答】是否完全可以由【知识库上下文】支持。

规则：
1. 如果回答中的每一个事实都能在上下文中找到依据，返回 PASS
2. 如果存在上下文没有支持的内容，返回 FAIL
3. 如果回答和上下文矛盾，返回 FAIL
4. 只输出 JSON，不要输出解释性文字

【知识库上下文】
{retrieved_context}

【AI回答】
{answer}

输出格式：
{
  "result": "PASS" 或 "FAIL",
  "unsupportedClaims": [],
  "suggestion": ""
}
```

---

## 4.5.3 Java 接口

```java
public interface GroundingCheckService {

    GroundingCheckResult check(GroundingCheckRequest request);

}
```

```java
@Data
public class GroundingCheckResult {
    private String result;
    private List<String> unsupportedClaims;
    private String suggestion;
}
```

---

# 5. 多轮对话实现方案

## 5.1 核心思想

多轮对话不能简单把所有历史消息塞给模型。

应该使用：

```text
会话存储
+
最近 N 轮
+
会话摘要
+
长期记忆
+
Query Rewrite
```

---

# 5.2 会话数据结构

## 5.2.1 chat_session

```sql
CREATE TABLE chat_session (
  id BIGINT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  title VARCHAR(255),
  model_name VARCHAR(64),
  summary TEXT,
  summary_token_count INT DEFAULT 0,
  status VARCHAR(32) DEFAULT 'ACTIVE',
  create_time DATETIME,
  update_time DATETIME
);
```

---

## 5.2.2 chat_message

```sql
CREATE TABLE chat_message (
  id BIGINT PRIMARY KEY,
  session_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  role VARCHAR(32) NOT NULL,
  content TEXT NOT NULL,
  token_count INT DEFAULT 0,
  metadata JSON,
  create_time DATETIME
);
```

---

## 5.2.3 role 类型

| role | 说明 |
|---|---|
| system | 系统提示 |
| user | 用户输入 |
| assistant | 模型回答 |
| tool | 工具调用结果 |

---

# 5.3 上下文构建策略

每次请求构建 Prompt 时，不加载所有历史消息，而是加载：

```text
System Prompt
+
Conversation Summary
+
Long-term Memory
+
Recent N Messages
+
RAG Retrieved Context
+
Tool Results
+
Current User Query
```

---

# 5.4 多轮对话流程

```text
用户输入
  ↓
保存 user message
  ↓
读取最近 N 轮消息
  ↓
读取会话摘要
  ↓
Query Rewrite
  ↓
RAG 检索
  ↓
构建 Prompt
  ↓
调用 LLM
  ↓
SSE 返回
  ↓
保存 assistant message
  ↓
判断是否需要更新 summary
  ↓
判断是否需要写入长期记忆
```

---

# 5.5 Message Window 策略

推荐配置：

| 参数 | 值 |
|---|---|
| recentMessageLimit | 最近 10 条消息 |
| maxRecentTokens | 4000 |
| summaryTriggerTokens | 6000 |
| summaryMaxTokens | 1000 |

---

# 5.6 Query Rewrite 与多轮对话结合

多轮对话中，检索知识库时应使用改写后的 query。

LLM 最终回答时保留原始问题。

```text
originalQuery：这个怎么配置？
rewrittenQuery：Milvus 向量数据库在 Docker Compose 中如何配置？
```

检索使用：

```text
rewrittenQuery
```

回答展示：

```text
originalQuery
```

---

# 6. 超长上下文记忆方案

## 6.1 分层记忆模型

超长上下文不能依赖模型本身的上下文窗口。

需要分层记忆：

```text
短期记忆：最近 N 轮消息
中期记忆：会话摘要
长期记忆：向量化用户记忆
外部知识：RAG 知识库
```

---

# 6.2 短期记忆

## 6.2.1 作用

用于保持当前对话连贯性。

适合处理：

```text
这个
那个
继续
还有呢
上面说的
```

---

## 6.2.2 实现方式

从 `chat_message` 表中查询最近 N 条消息：

```sql
SELECT *
FROM chat_message
WHERE session_id = ?
ORDER BY create_time DESC
LIMIT 10;
```

---

# 6.3 中期记忆：会话摘要

## 6.3.1 作用

当对话过长时，将较早的历史消息压缩成摘要。

摘要内容包括：

- 用户当前目标
- 已经确认的技术方案
- 已经排除的方案
- 关键业务约束
- 未完成事项

---

## 6.3.2 摘要 Prompt

```text
你是会话摘要助手。

请根据以下历史对话，生成适合后续 AI 对话使用的摘要。

要求：
1. 保留用户目标
2. 保留已经确定的技术方案
3. 保留关键约束
4. 保留待办事项
5. 删除闲聊和重复内容
6. 不要添加对话中没有的信息

历史摘要：
{old_summary}

新增对话：
{new_messages}

输出新的摘要：
```

---

## 6.3.3 摘要触发条件

满足任一条件时触发摘要：

```text
1. 当前会话总 token 数 > 6000
2. 最近未摘要消息数 > 10
3. 单次 Prompt 预计超过模型上下文 70%
```

---

## 6.3.4 摘要更新流程

```text
读取 old_summary
  ↓
读取尚未摘要的旧消息
  ↓
调用 Summary LLM
  ↓
更新 chat_session.summary
  ↓
标记消息 summarized = true
```

---

# 6.4 长期记忆：向量化记忆

## 6.4.1 作用

长期保存对后续对话有价值的信息。

例如：

```text
用户偏好 Java 技术栈
用户正在开发企业级 AI Agent 平台
用户使用 Spring Boot + Python FastAPI 架构
用户关注简历项目包装
```

---

## 6.4.2 不应该写入长期记忆的信息

以下内容不建议写入长期记忆：

- 临时问题
- 一次性代码错误
- 过期任务
- 敏感隐私
- 用户没有明确长期价值的随口表达

---

## 6.4.3 user_memory 表

```sql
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
```

---

## 6.4.4 长期记忆写入流程

```text
对话结束或消息保存后
  ↓
判断是否有长期价值
  ↓
抽取 memory
  ↓
Embedding 向量化
  ↓
写入 user_memory
  ↓
写入向量库
```

---

## 6.4.5 长期记忆检索流程

```text
用户当前问题
  ↓
Embedding
  ↓
从 user_memory 向量集合检索
  ↓
返回 TopK 相关记忆
  ↓
拼入 Prompt
```

---

# 6.5 Prompt 上下文预算

## 6.5.1 推荐 Token 分配

假设模型上下文为 32k：

| 内容 | Token 预算 |
|---|---|
| System Prompt | 1000 |
| Conversation Summary | 1500 |
| Long-term Memory | 1000 |
| Recent Messages | 4000 |
| RAG Context | 12000 |
| Tool Results | 4000 |
| Current Query | 1000 |
| Answer Budget | 8000 |

---

# 7. RAG 评估体系

## 7.1 为什么需要评估

RAG 优化不能只靠主观感觉。

需要建立固定测试集，评估每次升级是否真的提升命中率。

---

# 7.2 评估指标

| 指标 | 说明 |
|---|---|
| Hit Rate@K | TopK 中是否命中标准 Chunk |
| Recall@K | 标准答案相关 Chunk 被召回比例 |
| MRR | 正确 Chunk 排名越靠前越好 |
| Answer Faithfulness | 答案是否忠实于上下文 |
| Answer Relevance | 回答是否解决用户问题 |
| Citation Accuracy | 引用来源是否正确 |

---

# 7.3 测试集格式

```json
[
  {
    "question": "Redis 大 Key 怎么处理？",
    "expectedDocId": 1001,
    "expectedChunkIds": [10008, 10009],
    "answerKeywords": ["拆分", "异步删除", "bigkeys"]
  },
  {
    "question": "Hash 类型的大 Key 怎么拆？",
    "expectedDocId": 1001,
    "expectedChunkIds": [10012],
    "answerKeywords": ["业务维度", "用户维度", "时间维度"]
  }
]
```

---

# 7.4 评估任务接口

```http
POST /api/rag/evaluate
```

请求：

```json
{
  "kbId": 10,
  "datasetId": 1,
  "retrieverConfig": {
    "vectorTopN": 20,
    "keywordTopN": 20,
    "rerankTopK": 5
  }
}
```

响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "hitRateAt5": 0.89,
    "recallAt5": 0.84,
    "mrr": 0.76
  }
}
```

---

# 8. 新增接口清单

## 8.1 查询改写

```http
POST /api/query/rewrite
```

---

## 8.2 知识库混合检索

```http
POST /api/rag/retrieve
```

---

## 8.3 Rerank

```http
POST /api/rag/rerank
```

---

## 8.4 上下文压缩

```http
POST /api/rag/compress
```

---

## 8.5 答案事实性校验

```http
POST /api/answer/grounding-check
```

---

## 8.6 会话摘要更新

```http
POST /api/memory/summary/update
```

---

## 8.7 长期记忆写入

```http
POST /api/memory/long-term/save
```

---

## 8.8 长期记忆检索

```http
POST /api/memory/long-term/search
```

---

# 9. 数据库升级脚本

## 9.1 chat_session 增加摘要字段

```sql
ALTER TABLE chat_session
ADD COLUMN summary TEXT,
ADD COLUMN summary_token_count INT DEFAULT 0,
ADD COLUMN last_summary_message_id BIGINT,
ADD COLUMN update_time DATETIME;
```

---

## 9.2 chat_message 增加元数据字段

```sql
ALTER TABLE chat_message
ADD COLUMN token_count INT DEFAULT 0,
ADD COLUMN summarized TINYINT DEFAULT 0,
ADD COLUMN metadata JSON;
```

---

## 9.3 新增 knowledge_chunk 表

```sql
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
```

---

## 9.4 新增 user_memory 表

```sql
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
```

---

## 9.5 新增 rag_eval_dataset 表

```sql
CREATE TABLE rag_eval_dataset (
  id BIGINT PRIMARY KEY,
  kb_id BIGINT NOT NULL,
  name VARCHAR(255),
  description TEXT,
  create_time DATETIME
);
```

---

## 9.6 新增 rag_eval_question 表

```sql
CREATE TABLE rag_eval_question (
  id BIGINT PRIMARY KEY,
  dataset_id BIGINT NOT NULL,
  question TEXT NOT NULL,
  expected_doc_id BIGINT,
  expected_chunk_ids JSON,
  answer_keywords JSON,
  create_time DATETIME
);
```

---

# 10. 配置项

## 10.1 application.yml

```yaml
agent:
  rag:
    vector-top-n: 20
    keyword-top-n: 20
    rerank-top-k: 5
    min-score: 0.65
    enable-hybrid-search: true
    enable-rerank: true
    enable-context-compress: true

  memory:
    recent-message-limit: 10
    max-recent-tokens: 4000
    summary-trigger-tokens: 6000
    summary-max-tokens: 1000
    enable-long-term-memory: true
    long-term-memory-top-k: 5

  hallucination:
    enable-grounding-check: true
    max-regenerate-times: 1
    strict-source-citation: true
```

---

# 11. Java 包结构建议

```text
com.company.agent
 ├── chat
 │    ├── controller
 │    ├── service
 │    ├── domain
 │    └── repository
 ├── rag
 │    ├── retriever
 │    ├── rerank
 │    ├── chunk
 │    ├── evaluation
 │    └── prompt
 ├── memory
 │    ├── shortterm
 │    ├── summary
 │    ├── longterm
 │    └── token
 ├── hallucination
 │    ├── grounding
 │    └── citation
 ├── llm
 │    ├── gateway
 │    ├── ollama
 │    └── model
 └── common
      ├── response
      ├── exception
      └── config
```

---

# 12. Python Agent Service 包结构建议

```text
python-agent
 ├── app
 │    ├── main.py
 │    ├── api
 │    │    ├── rewrite.py
 │    │    ├── rerank.py
 │    │    ├── compress.py
 │    │    ├── grounding.py
 │    │    └── summary.py
 │    ├── services
 │    │    ├── llm_service.py
 │    │    ├── embedding_service.py
 │    │    ├── rerank_service.py
 │    │    ├── summary_service.py
 │    │    └── grounding_service.py
 │    ├── prompts
 │    │    ├── query_rewrite.txt
 │    │    ├── rag_answer.txt
 │    │    ├── grounding_check.txt
 │    │    └── summary.txt
 │    └── schemas
 │         ├── request.py
 │         └── response.py
 └── requirements.txt
```

---

# 13. Codex 开发任务拆分

## 13.1 第一阶段：RAG 检索升级

### 目标

提升知识库召回准确率。

### 任务

1. 改造 `knowledge_chunk` 表
2. 文档解析时写入 metadata
3. 增加 Query Rewrite 接口
4. 增加向量检索 + BM25 检索
5. 增加结果合并与去重
6. 增加 Rerank 接口
7. 最终返回 TopK Chunk

### 验收标准

- 支持根据 rewrittenQuery 检索
- 支持 vectorScore、keywordScore、rerankScore
- 支持返回来源文档、章节和页码
- Top5 结果可解释

---

## 13.2 第二阶段：防幻觉升级

### 目标

让模型只基于知识库回答。

### 任务

1. 增加 RAG Prompt 模板
2. 增加 minScore 阈值判断
3. 回答中强制带引用来源
4. 增加 Answer Grounding Checker
5. Grounding FAIL 时重写或拒答

### 验收标准

- 检索低分时不会强行回答
- 回答必须带来源
- 无依据内容会被拦截
- 企业内部规则不会被模型凭空编造

---

## 13.3 第三阶段：多轮对话升级

### 目标

支持上下文连续理解。

### 任务

1. chat_session 增加 summary 字段
2. chat_message 增加 token_count、summarized 字段
3. 请求时加载最近 N 条消息
4. 使用 Query Rewrite 解决指代
5. Prompt 中拼接 summary + recentMessages
6. SSE 返回完成后保存 assistant message

### 验收标准

- 用户问“这个怎么配置”时能理解上下文
- 不需要把所有历史消息塞入 Prompt
- 每轮消息都能持久化

---

## 13.4 第四阶段：长上下文记忆升级

### 目标

支持超长对话不中断、不丢失核心信息。

### 任务

1. 实现 Summary Memory
2. 超过 token 阈值自动更新摘要
3. 实现 user_memory 表
4. 实现长期记忆抽取
5. 实现长期记忆向量化存储
6. 请求时检索相关长期记忆并拼入 Prompt

### 验收标准

- 长对话不会超过上下文限制
- 历史目标和约束能被持续保留
- 长期偏好能在新会话中召回

---

## 13.5 第五阶段：RAG 评估体系

### 目标

可量化验证 RAG 优化效果。

### 任务

1. 新增 rag_eval_dataset 表
2. 新增 rag_eval_question 表
3. 增加 `/api/rag/evaluate` 接口
4. 计算 Hit Rate@K
5. 计算 Recall@K
6. 计算 MRR
7. 输出评估报告

### 验收标准

- 可以批量跑评估集
- 可以对比优化前后指标
- 支持保存评估结果

---

# 14. 关键伪代码

## 14.1 Chat 请求主流程

```java
public Flux<String> chat(ChatRequest request) {

    saveUserMessage(request);

    List<Message> recentMessages = messageService.getRecentMessages(
        request.getSessionId(),
        memoryConfig.getRecentMessageLimit()
    );

    String summary = sessionService.getSummary(request.getSessionId());

    String rewrittenQuery = queryRewriteService.rewrite(
        request.getUserQuery(),
        recentMessages
    );

    List<ChunkHit> chunks = retrieverService.retrieve(
        request.getKbId(),
        rewrittenQuery
    );

    if (chunks.isEmpty() || chunks.get(0).getRerankScore() < ragConfig.getMinScore()) {
        return Flux.just("根据当前知识库资料，暂未查询到足够相关的信息。");
    }

    String prompt = promptBuilder.build(
        summary,
        recentMessages,
        chunks,
        request.getUserQuery()
    );

    Flux<String> answerStream = llmGateway.streamChat(prompt);

    return answerStream
        .doOnComplete(() -> {
            saveAssistantMessage();
            memoryService.updateIfNeeded(request.getSessionId());
        });
}
```

---

## 14.2 Hybrid Search 伪代码

```java
public List<ChunkHit> retrieve(RetrieveRequest request) {

    List<ChunkHit> vectorHits = vectorSearch(
        request.getRewrittenQuery(),
        request.getVectorTopN()
    );

    List<ChunkHit> keywordHits = bm25Search(
        request.getRewrittenQuery(),
        request.getKeywordTopN()
    );

    List<ChunkHit> mergedHits = mergeAndDeduplicate(vectorHits, keywordHits);

    List<ChunkHit> rerankedHits = rerankService.rerank(
        request.getRewrittenQuery(),
        mergedHits
    );

    return rerankedHits.stream()
        .limit(request.getFinalTopK())
        .toList();
}
```

---

## 14.3 Summary Memory 伪代码

```java
public void updateSummaryIfNeeded(Long sessionId) {

    int unsummarizedTokens = messageService.countUnsummarizedTokens(sessionId);

    if (unsummarizedTokens < memoryConfig.getSummaryTriggerTokens()) {
        return;
    }

    String oldSummary = sessionService.getSummary(sessionId);
    List<Message> unsummarizedMessages = messageService.getUnsummarizedMessages(sessionId);

    String newSummary = summaryService.summarize(oldSummary, unsummarizedMessages);

    sessionService.updateSummary(sessionId, newSummary);
    messageService.markSummarized(unsummarizedMessages);
}
```

---

# 15. 面试表达版本

如果面试官问：

## 15.1 知识库命中率怎么提升？

可以回答：

```text
我们不是只做简单向量检索，而是做了一套完整 RAG 检索链路。首先对文档做结构化切片，并给每个 Chunk 添加标题、章节、页码、标签等 Metadata。查询时先结合多轮上下文做 Query Rewrite，把“这个、那个”等问题改写成完整问题。检索层采用 Hybrid Search，把向量召回和 BM25 关键词召回结合，解决专业术语、字段名、接口名等问题命中不稳定的问题。最后使用 Rerank 对候选 Chunk 精排，取 TopK 进入 Prompt。
```

---

## 15.2 如何防止 AI 幻觉？

可以回答：

```text
我们主要通过四层机制防止幻觉。第一层是检索阈值，如果知识库召回结果低于相似度阈值，直接拒答，不让模型强行回答。第二层是 Prompt 约束，要求模型只能基于知识库上下文回答，并且必须引用来源。第三层是答案生成后做 Grounding Check，判断回答中的事实是否都能被上下文支持。第四层是区分知识库问答和通用聊天模式，避免模型把通用知识当成企业内部规则。
```

---

## 15.3 多轮对话怎么实现？

可以回答：

```text
多轮对话不是把所有历史消息全部塞给模型，而是通过 Session + Message 持久化每轮消息。每次请求时，我们加载会话摘要、最近 N 轮对话、长期记忆和知识库检索结果，然后由 Prompt Builder 统一组装。对于“这个怎么配置”这类指代问题，会先通过 Query Rewrite 改写成完整问题，再进行知识库检索。
```

---

## 15.4 超长上下文怎么记忆？

可以回答：

```text
我们采用分层记忆机制。短期记忆保存最近 N 轮对话，用于保证当前上下文连续；中期记忆通过 Summary Memory 把较早历史对话压缩成摘要；长期记忆会抽取用户长期目标、偏好和项目约束，向量化后写入 user_memory 集合。每次对话时，根据当前问题检索相关长期记忆并拼入 Prompt，从而避免无限堆历史消息。
```

---

# 16. 最终升级目标

完成本次升级后，Agent 平台应具备以下能力：

- 知识库检索命中率更高
- 支持混合检索和 Rerank
- 支持多轮 Query Rewrite
- 回答必须基于知识库上下文
- 低置信检索结果自动拒答
- 回答支持来源引用
- 支持答案事实性校验
- 支持短期记忆、中期摘要、长期记忆
- 支持超长对话不中断
- 支持 RAG 效果量化评估

---

# 17. 参考资料

- LangGraph Persistence / Checkpointer：用于 Agent 状态持久化、会话线程恢复、对话记忆。
- LangGraph Memory：用于短期记忆、长期记忆、线程级状态管理。
- Milvus Hybrid Search：用于 Dense Vector + Sparse BM25 混合检索。
- Milvus BM25 Function：用于全文检索和关键词召回。
- RAG Grounding 思路：通过检索上下文、Prompt 约束和后处理校验降低幻觉。
