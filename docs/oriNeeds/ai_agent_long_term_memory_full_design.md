# 企业级 AI Agent 平台长期记忆模块完整技术文档

## 文档定位

本文档用于升级已有《企业级 AI Agent 平台》，重点补充长期记忆 Long-Term Memory 的完整实现方案。

本模块解决以下问题：

1. 长期记忆应该存在哪里？
2. 长期记忆如何被检索？
3. 长期记忆什么时候写入或更新？
4. 长期记忆什么时候删除或失效？
5. 如何避免长期记忆越来越脏？
6. 如何让 Codex 按模块改造现有 Agent 项目？

本文档可直接交给 Codex，用于升级之前的 Agent 项目。

---

# 1. 长期记忆模块目标

## 1.1 背景

现有 Agent 平台已经具备：

- AI 对话
- RAG 知识库
- 多轮对话
- 会话摘要
- Tool Calling
- 工作流编排

但目前 Agent 只能理解当前会话，跨会话能力较弱。

例如用户之前已经说过：

```text
这个 Agent 项目后端统一用 Spring Boot。
向量库先用 Milvus。
这个项目主要用于 Java 后端面试。
```

如果开启新会话，系统无法自动记住这些长期背景。

因此需要新增 Long-Term Memory 模块，让 Agent 能够跨会话记住用户长期偏好、项目背景、技术选型和关键约束。

---

## 1.2 核心目标

长期记忆模块需要实现：

- 记忆抽取
- 记忆存储
- 记忆向量化
- 记忆语义检索
- 记忆更新
- 记忆删除
- 记忆过期
- 记忆去重
- 记忆冲突处理
- 记忆审计
- 记忆可配置开关

---

# 2. 长期记忆总体架构

## 2.1 存储架构

长期记忆不建议只存在 MySQL，也不建议只存在向量库。

推荐采用：

```text
MySQL / PostgreSQL
  ↓
存储记忆原文、元数据、生命周期、状态、审计字段

Milvus / Qdrant
  ↓
存储 memory embedding，用于语义检索

Redis
  ↓
可选，用于缓存高频召回的记忆
```

---

## 2.2 为什么这样设计？

### MySQL 负责管理

MySQL 适合做：

- 记忆原文存储
- 记忆状态管理
- 权限隔离
- 删除与恢复
- 版本管理
- 审计追踪
- 过期时间
- 访问次数
- 来源会话追溯

---

### 向量数据库负责检索

Milvus / Qdrant 适合做：

- 语义相似度检索
- 按 user_id 过滤
- 按 memory_type 过滤
- TopK 召回相关记忆
- 跨会话记忆检索

---

### Redis 负责加速

Redis 可选，适合做：

- 热点记忆缓存
- 当前用户最近召回记忆缓存
- 记忆检索结果短期缓存

---

# 3. 长期记忆存储设计

## 3.1 MySQL 表：user_memory

```sql
CREATE TABLE user_memory (
  id BIGINT PRIMARY KEY,
  user_id BIGINT NOT NULL,

  memory_type VARCHAR(64) NOT NULL,
  content TEXT NOT NULL,
  summary VARCHAR(512),

  vector_id VARCHAR(128),
  collection_name VARCHAR(128),

  importance_score DECIMAL(5, 2) DEFAULT 0,
  confidence_score DECIMAL(5, 2) DEFAULT 0,

  status VARCHAR(32) DEFAULT 'ACTIVE',

  source_session_id BIGINT,
  source_message_id BIGINT,
  source_type VARCHAR(64),

  access_count INT DEFAULT 0,
  last_access_time DATETIME,

  expire_time DATETIME,

  replaced_by BIGINT,
  version INT DEFAULT 1,

  metadata JSON,

  create_time DATETIME,
  update_time DATETIME
);
```

---

## 3.2 字段说明

| 字段 | 说明 |
|---|---|
| id | 记忆主键 |
| user_id | 所属用户 |
| memory_type | 记忆类型 |
| content | 记忆原文 |
| summary | 短摘要，用于列表展示 |
| vector_id | 向量库中的向量 ID |
| collection_name | 向量集合名称 |
| importance_score | 重要度分数 |
| confidence_score | 抽取可信度 |
| status | 记忆状态 |
| source_session_id | 来源会话 |
| source_message_id | 来源消息 |
| source_type | 来源类型 |
| access_count | 被召回次数 |
| last_access_time | 最近一次被召回时间 |
| expire_time | 过期时间 |
| replaced_by | 被哪条新记忆替代 |
| version | 版本 |
| metadata | 扩展元数据 |
| create_time | 创建时间 |
| update_time | 更新时间 |

---

## 3.3 status 枚举

```text
ACTIVE       生效中
DELETED      用户主动删除
EXPIRED      已过期
SUPERSEDED   被新记忆替代
DISABLED     系统禁用
```

---

## 3.4 memory_type 枚举

```text
project              项目背景
preference           用户偏好
constraint           长期约束
technical_decision   技术决策
profile              用户工作方式
todo                 长期待办
fact                 普通事实
other                其他
```

---

## 3.5 示例数据

```json
{
  "id": 10001,
  "userId": 1,
  "memoryType": "technical_decision",
  "content": "用户的企业级 AI Agent 项目后端统一使用 Spring Boot，Python FastAPI 负责 Agent 服务。",
  "summary": "Agent 项目采用 Spring Boot + Python FastAPI 架构",
  "importanceScore": 0.92,
  "confidenceScore": 0.88,
  "status": "ACTIVE",
  "sourceSessionId": 20001,
  "sourceMessageId": 30001,
  "expireTime": null
}
```

---

# 4. 向量数据库设计

## 4.1 Milvus Collection：user_memory_vector

推荐字段：

```text
id              VARCHAR / INT64
memory_id       INT64
user_id         INT64
memory_type     VARCHAR
status          VARCHAR
importance      FLOAT
embedding       FLOAT_VECTOR
create_time     INT64
```

---

## 4.2 Qdrant Collection：user_memory_vector

Point 示例：

```json
{
  "id": "mem_10001",
  "vector": [0.012, 0.921, 0.311],
  "payload": {
    "memory_id": 10001,
    "user_id": 1,
    "memory_type": "technical_decision",
    "status": "ACTIVE",
    "importance": 0.92,
    "create_time": 1760000000
  }
}
```

---

## 4.3 向量库过滤条件

检索长期记忆时必须按用户隔离。

过滤条件：

```text
user_id = 当前用户
status = ACTIVE
memory_type in 允许类型
```

禁止跨用户检索。

---

# 5. 长期记忆写入流程

## 5.1 写入触发时机

长期记忆不是每句话都写。

推荐触发点：

| 触发点 | 是否推荐 |
|---|---|
| 每轮对话结束后异步判断 | 推荐 |
| 会话摘要更新时抽取 | 强烈推荐 |
| 用户明确说“以后/记住/统一用” | 必须立即写入 |
| 项目关键配置变更 | 必须写入或更新 |
| Tool 执行产生长期结果 | 可选 |
| 普通闲聊 | 不写入 |

---

## 5.2 写入链路

```text
Assistant 回复完成
  ↓
Memory Extractor 判断是否值得保存
  ↓
抽取结构化 MemoryCandidate
  ↓
Memory Deduplicator 去重
  ↓
Memory Conflict Checker 冲突检测
  ↓
Memory Updater 新增或更新 MySQL
  ↓
Embedding Service 生成向量
  ↓
Vector Store 写入 Milvus / Qdrant
  ↓
写入审计日志
```

---

## 5.3 MemoryCandidate 数据结构

```java
@Data
public class MemoryCandidate {

    private Boolean shouldSave;

    private String memoryType;

    private String content;

    private String summary;

    private BigDecimal importanceScore;

    private BigDecimal confidenceScore;

    private LocalDateTime expireTime;

    private Long sourceSessionId;

    private Long sourceMessageId;

    private Map<String, Object> metadata;
}
```

---

## 5.4 Memory Extractor Prompt

```text
你是长期记忆抽取器。

请判断下面对话中是否存在值得长期保存的信息。

值得保存的信息包括：
1. 用户长期偏好
2. 项目长期背景
3. 已确定的技术方案
4. 长期约束
5. 后续对话需要持续参考的信息
6. 用户明确要求记住的信息

不要保存：
1. 临时问题
2. 闲聊
3. 一次性报错
4. 重复内容
5. 没有长期价值的信息
6. 敏感隐私信息
7. 用户没有要求保存的敏感属性

如果存在值得保存的信息，请抽取成简洁、明确、可复用的记忆。

只输出 JSON，不要输出解释。

用户消息：
{user_message}

AI 回复：
{assistant_message}

已有会话摘要：
{session_summary}

输出格式：
{
  "shouldSave": true,
  "memoryType": "project | preference | constraint | technical_decision | profile | todo | fact | other",
  "content": "",
  "summary": "",
  "importanceScore": 0.0,
  "confidenceScore": 0.0,
  "expireTime": null
}
```

---

## 5.5 写入判断规则

### 必须写入

用户出现以下表达：

```text
以后都...
以后这个项目...
记住...
后续统一...
从现在开始...
这个项目固定用...
我的偏好是...
```

---

### 建议写入

内容属于：

```text
长期项目背景
技术选型
架构决策
用户长期目标
长期约束
跨会话需要使用的信息
```

---

### 不写入

内容属于：

```text
临时代码报错
一次性命令
今天的临时任务
闲聊
重复信息
无明确长期价值的信息
```

---

# 6. 长期记忆检索流程

## 6.1 检索触发时机

每次用户发送消息时，在构建 Prompt 前检索长期记忆。

完整链路：

```text
用户当前问题
  ↓
Query Rewrite
  ↓
Embedding 当前问题
  ↓
向量数据库按 user_id 过滤检索 TopK
  ↓
按 score + importance_score 重新排序
  ↓
回查 MySQL 获取原文
  ↓
更新 access_count 与 last_access_time
  ↓
拼入 Prompt
```

---

## 6.2 检索参数

```yaml
agent:
  memory:
    long-term:
      enabled: true
      top-k: 5
      min-score: 0.72
      max-tokens: 1000
      enable-rerank: true
      enable-cache: true
      cache-ttl-seconds: 300
```

---

## 6.3 检索请求对象

```java
@Data
public class MemorySearchRequest {

    private Long userId;

    private String query;

    private String rewrittenQuery;

    private List<String> memoryTypes;

    private Integer topK;

    private BigDecimal minScore;
}
```

---

## 6.4 检索响应对象

```java
@Data
public class MemoryHit {

    private Long memoryId;

    private String memoryType;

    private String content;

    private String summary;

    private Double vectorScore;

    private BigDecimal importanceScore;

    private Double finalScore;

    private LocalDateTime createTime;
}
```

---

## 6.5 最终排序公式

推荐：

```text
finalScore = vectorScore * 0.75 + importanceScore * 0.25
```

如果业务更重视新近记忆，可加入时间衰减：

```text
finalScore = vectorScore * 0.65
           + importanceScore * 0.25
           + recencyScore * 0.10
```

---

## 6.6 回查 MySQL

向量库返回 memory_id 后：

```sql
SELECT *
FROM user_memory
WHERE user_id = ?
  AND status = 'ACTIVE'
  AND id IN (...)
ORDER BY importance_score DESC;
```

---

## 6.7 更新访问记录

```sql
UPDATE user_memory
SET access_count = access_count + 1,
    last_access_time = NOW(),
    update_time = NOW()
WHERE user_id = ?
  AND id IN (...);
```

---

# 7. 长期记忆拼入 Prompt

## 7.1 Prompt 位置

长期记忆应该放在：

```text
System Prompt
  ↓
Conversation Summary
  ↓
Long-term Memory
  ↓
Recent Messages
  ↓
RAG Context
  ↓
Tool Results
  ↓
Current User Query
```

---

## 7.2 Prompt 模板

```text
【长期记忆】
以下是和当前问题相关的用户长期信息，请在回答时参考。
不要泄露无关记忆，不要把长期记忆当成知识库事实来源。

{long_term_memories}
```

---

## 7.3 示例

```text
【长期记忆】
1. 用户正在开发企业级 AI Agent 平台。
2. 用户偏好使用 Java / Spring Boot 作为主要后端技术栈。
3. 用户希望该项目可以用于 Java 后端简历和面试讲解。
```

---

## 7.4 注意事项

长期记忆不能替代知识库。

例如：

- 长期记忆用于个性化和上下文连续
- RAG 知识库用于事实依据
- 企业制度、接口文档、合同内容必须来自 RAG 知识库

---

# 8. 长期记忆更新机制

## 8.1 更新类型

长期记忆更新分为四类：

```text
新增
覆盖
合并
失效
```

---

## 8.2 新增记忆

当没有相似记忆时，新增一条。

判断逻辑：

```text
similarity < 0.80
  ↓
INSERT new memory
```

---

## 8.3 覆盖记忆

当新记忆与旧记忆属于同一主题，但内容发生变化时，应覆盖旧记忆。

例如：

旧记忆：

```text
用户的 Agent 项目使用 Milvus 作为向量库。
```

新记忆：

```text
用户决定 Agent 项目向量库改用 Qdrant。
```

处理：

```text
旧记忆 status = SUPERSEDED
新记忆 status = ACTIVE
旧记忆 replaced_by = 新记忆 ID
```

---

## 8.4 合并记忆

当新旧记忆互补时，合并为更完整记忆。

旧记忆：

```text
用户的 Agent 项目使用 Spring Boot。
```

新记忆：

```text
用户的 Agent 项目使用 Python FastAPI 承载 LangGraph。
```

合并后：

```text
用户的 Agent 项目采用 Spring Boot 作为主后端，Python FastAPI 承载 LangGraph Agent 服务。
```

处理：

```text
旧记忆 status = SUPERSEDED
新记忆写入合并后内容
```

---

## 8.5 失效记忆

当记忆已经过期或用户主动删除时，标记为失效。

```text
status = EXPIRED / DELETED
```

---

# 9. 去重与冲突检测

## 9.1 去重流程

```text
MemoryCandidate
  ↓
Embedding
  ↓
在当前用户 memory collection 中检索相似记忆 Top5
  ↓
similarity > 0.90 判定为重复
  ↓
不新增，只更新 update_time 或 importance_score
```

---

## 9.2 冲突检测

需要判断新记忆是否和旧记忆冲突。

冲突示例：

```text
旧：用户项目向量库使用 Milvus。
新：用户项目向量库改用 Qdrant。
```

非冲突示例：

```text
旧：用户项目后端使用 Spring Boot。
新：用户项目 AI 服务使用 Python FastAPI。
```

---

## 9.3 Conflict Checker Prompt

```text
你是长期记忆冲突判断器。

请判断【新记忆】和【已有记忆】之间的关系。

关系类型：
1. DUPLICATE：重复
2. CONFLICT：冲突，新记忆应该覆盖旧记忆
3. COMPLEMENTARY：互补，应该合并
4. UNRELATED：无关，应该新增

只输出 JSON。

已有记忆：
{existing_memory}

新记忆：
{new_memory}

输出格式：
{
  "relation": "DUPLICATE | CONFLICT | COMPLEMENTARY | UNRELATED",
  "reason": "",
  "mergedContent": ""
}
```

---

# 10. 长期记忆删除机制

## 10.1 删除类型

| 删除类型 | 说明 |
|---|---|
| 用户主动删除 | 用户明确要求忘记 |
| 过期删除 | expire_time 到期 |
| 覆盖删除 | 被新记忆替代 |
| 低价值清理 | 长期未使用且重要度低 |
| 管理员删除 | 后台管理操作 |

---

## 10.2 用户主动删除

用户说：

```text
忘掉我之前说的技术栈偏好。
```

系统需要：

```text
识别删除意图
  ↓
检索相关记忆
  ↓
标记 MySQL status = DELETED
  ↓
删除或禁用向量库向量
  ↓
写审计日志
```

---

## 10.3 删除 SQL

```sql
UPDATE user_memory
SET status = 'DELETED',
    update_time = NOW()
WHERE user_id = ?
  AND id = ?;
```

---

## 10.4 向量库处理

推荐两种方案：

### 方案 A：物理删除向量

优点：

- 检索不会返回
- 存储干净

缺点：

- 不方便恢复

---

### 方案 B：向量保留，但 status 改为 DELETED

优点：

- 可审计
- 可恢复

缺点：

- 检索必须强制过滤 status = ACTIVE

---

## 10.5 推荐方案

MVP 阶段推荐：

```text
MySQL 软删除
+
向量库 payload/status 同步更新为 DELETED
+
检索时强制过滤 ACTIVE
```

如果向量库不方便更新 payload，则物理删除向量。

---

## 10.6 过期清理任务

每天执行：

```sql
UPDATE user_memory
SET status = 'EXPIRED',
    update_time = NOW()
WHERE status = 'ACTIVE'
  AND expire_time IS NOT NULL
  AND expire_time < NOW();
```

---

## 10.7 低价值清理任务

每周执行：

```sql
UPDATE user_memory
SET status = 'EXPIRED',
    update_time = NOW()
WHERE status = 'ACTIVE'
  AND importance_score < 0.3
  AND access_count = 0
  AND create_time < DATE_SUB(NOW(), INTERVAL 180 DAY);
```

---

# 11. 记忆审计日志

## 11.1 user_memory_log 表

```sql
CREATE TABLE user_memory_log (
  id BIGINT PRIMARY KEY,
  memory_id BIGINT,
  user_id BIGINT NOT NULL,
  action VARCHAR(64) NOT NULL,
  before_content TEXT,
  after_content TEXT,
  operator_type VARCHAR(64),
  operator_id BIGINT,
  reason VARCHAR(512),
  create_time DATETIME
);
```

---

## 11.2 action 枚举

```text
CREATE
UPDATE
DELETE
EXPIRE
SUPERSEDE
MERGE
ACCESS
```

---

# 12. 接口设计

## 12.1 抽取长期记忆

```http
POST /api/memory/extract
```

请求：

```json
{
  "userId": 1,
  "sessionId": 1001,
  "userMessage": "以后这个 Agent 项目后端统一用 Spring Boot。",
  "assistantMessage": "好的，后续我会按 Spring Boot 架构继续设计。",
  "sessionSummary": "用户正在开发企业级 AI Agent 平台。"
}
```

响应：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "shouldSave": true,
    "memoryType": "technical_decision",
    "content": "用户的 Agent 项目后端统一使用 Spring Boot。",
    "importanceScore": 0.9
  }
}
```

---

## 12.2 保存长期记忆

```http
POST /api/memory/save
```

请求：

```json
{
  "userId": 1,
  "memoryType": "technical_decision",
  "content": "用户的 Agent 项目后端统一使用 Spring Boot。",
  "sourceSessionId": 1001,
  "sourceMessageId": 2001
}
```

---

## 12.3 搜索长期记忆

```http
POST /api/memory/search
```

请求：

```json
{
  "userId": 1,
  "query": "这个 Agent 项目怎么做长期记忆？",
  "topK": 5,
  "memoryTypes": ["project", "preference", "technical_decision", "constraint"]
}
```

响应：

```json
{
  "code": 0,
  "message": "success",
  "data": [
    {
      "memoryId": 10001,
      "memoryType": "technical_decision",
      "content": "用户的 Agent 项目后端统一使用 Spring Boot。",
      "vectorScore": 0.86,
      "importanceScore": 0.9,
      "finalScore": 0.87
    }
  ]
}
```

---

## 12.4 更新长期记忆

```http
PUT /api/memory/{memoryId}
```

请求：

```json
{
  "content": "用户的 Agent 项目后端采用 Spring Boot，Python FastAPI 负责 Agent 服务。",
  "memoryType": "technical_decision",
  "importanceScore": 0.95
}
```

---

## 12.5 删除长期记忆

```http
DELETE /api/memory/{memoryId}
```

响应：

```json
{
  "code": 0,
  "message": "success",
  "data": true
}
```

---

## 12.6 用户自然语言删除记忆

```http
POST /api/memory/delete-by-intent
```

请求：

```json
{
  "userId": 1,
  "query": "忘掉我之前说的 Milvus 方案"
}
```

处理逻辑：

```text
删除意图识别
  ↓
搜索相关长期记忆
  ↓
如果高置信命中，删除
  ↓
如果命中多条且不确定，返回候选项让用户确认
```

---

## 12.7 列出用户长期记忆

```http
GET /api/memory/list?userId=1&status=ACTIVE
```

---

# 13. Java 服务设计

## 13.1 MemoryService

```java
public interface MemoryService {

    MemoryExtractResult extract(MemoryExtractRequest request);

    MemorySaveResult save(MemorySaveRequest request);

    List<MemoryHit> search(MemorySearchRequest request);

    MemoryUpdateResult update(Long memoryId, MemoryUpdateRequest request);

    Boolean delete(Long userId, Long memoryId);

    void expireMemories();

    void cleanupLowValueMemories();
}
```

---

## 13.2 MemoryExtractor

```java
public interface MemoryExtractor {

    MemoryCandidate extract(
        String userMessage,
        String assistantMessage,
        String sessionSummary
    );
}
```

---

## 13.3 MemoryDeduplicator

```java
public interface MemoryDeduplicator {

    DeduplicateResult deduplicate(
        Long userId,
        MemoryCandidate candidate
    );
}
```

---

## 13.4 MemoryConflictChecker

```java
public interface MemoryConflictChecker {

    ConflictCheckResult check(
        MemoryCandidate candidate,
        List<UserMemory> existingMemories
    );
}
```

---

## 13.5 MemoryVectorStore

```java
public interface MemoryVectorStore {

    String upsert(MemoryVector vector);

    List<MemoryVectorHit> search(MemoryVectorSearchRequest request);

    Boolean delete(String vectorId);

    Boolean updateStatus(String vectorId, String status);
}
```

---

# 14. Python Agent Service 设计

## 14.1 新增目录

```text
python-agent
 ├── app
 │    ├── api
 │    │    ├── memory_extract.py
 │    │    ├── memory_conflict.py
 │    │    └── memory_summary.py
 │    ├── services
 │    │    ├── memory_extractor.py
 │    │    ├── memory_conflict_checker.py
 │    │    ├── embedding_service.py
 │    │    └── llm_service.py
 │    └── prompts
 │         ├── memory_extract.txt
 │         ├── memory_conflict.txt
 │         └── memory_merge.txt
```

---

## 14.2 FastAPI：记忆抽取接口

```python
from fastapi import APIRouter
from pydantic import BaseModel
from typing import Optional

router = APIRouter()

class MemoryExtractRequest(BaseModel):
    user_message: str
    assistant_message: str
    session_summary: Optional[str] = None

class MemoryExtractResponse(BaseModel):
    should_save: bool
    memory_type: Optional[str] = None
    content: Optional[str] = None
    summary: Optional[str] = None
    importance_score: float = 0.0
    confidence_score: float = 0.0
    expire_time: Optional[str] = None

@router.post("/memory/extract", response_model=MemoryExtractResponse)
def extract_memory(request: MemoryExtractRequest):
    # 1. 构造 Prompt
    # 2. 调用 LLM
    # 3. 解析 JSON
    # 4. 返回结构化结果
    pass
```

---

# 15. Chat 主流程集成

## 15.1 请求前检索长期记忆

```java
public PromptContext buildPromptContext(ChatRequest request) {

    List<Message> recentMessages = messageService.getRecentMessages(
        request.getSessionId(),
        10
    );

    String summary = sessionService.getSummary(request.getSessionId());

    String rewrittenQuery = queryRewriteService.rewrite(
        request.getUserQuery(),
        recentMessages
    );

    List<MemoryHit> longTermMemories = memoryService.search(
        MemorySearchRequest.builder()
            .userId(request.getUserId())
            .query(request.getUserQuery())
            .rewrittenQuery(rewrittenQuery)
            .topK(5)
            .build()
    );

    List<ChunkHit> ragChunks = ragService.retrieve(
        request.getKbId(),
        rewrittenQuery
    );

    return PromptContext.builder()
        .summary(summary)
        .recentMessages(recentMessages)
        .longTermMemories(longTermMemories)
        .ragChunks(ragChunks)
        .userQuery(request.getUserQuery())
        .build();
}
```

---

## 15.2 回复后异步更新长期记忆

```java
public void afterAssistantReply(ChatRequest request, String assistantAnswer) {

    asyncExecutor.submit(() -> {

        MemoryCandidate candidate = memoryExtractor.extract(
            request.getUserQuery(),
            assistantAnswer,
            sessionService.getSummary(request.getSessionId())
        );

        if (!candidate.getShouldSave()) {
            return;
        }

        memoryService.saveWithDedupAndConflictCheck(
            request.getUserId(),
            request.getSessionId(),
            request.getMessageId(),
            candidate
        );
    });
}
```

---

# 16. 保存逻辑伪代码

```java
public MemorySaveResult saveWithDedupAndConflictCheck(
    Long userId,
    Long sessionId,
    Long messageId,
    MemoryCandidate candidate
) {
    // 1. 生成 candidate embedding
    float[] embedding = embeddingService.embed(candidate.getContent());

    // 2. 检索相似历史记忆
    List<MemoryHit> similarMemories = memoryVectorStore.search(
        userId,
        embedding,
        5
    );

    // 3. 去重
    if (similarMemories.get(0).getVectorScore() > 0.90) {
        UserMemory existing = memoryRepository.findById(
            similarMemories.get(0).getMemoryId()
        );

        memoryRepository.updateAccessOrImportance(existing.getId());
        memoryLogService.logDuplicate(existing, candidate);
        return MemorySaveResult.duplicate(existing.getId());
    }

    // 4. 冲突/互补判断
    ConflictCheckResult conflict = conflictChecker.check(candidate, similarMemories);

    if (conflict.isConflict()) {
        UserMemory oldMemory = memoryRepository.findById(conflict.getTargetMemoryId());

        UserMemory newMemory = memoryRepository.insert(candidate);

        memoryRepository.markSuperseded(oldMemory.getId(), newMemory.getId());

        vectorStore.updateStatus(oldMemory.getVectorId(), "SUPERSEDED");
        vectorStore.upsert(newMemory);

        memoryLogService.logSupersede(oldMemory, newMemory);

        return MemorySaveResult.created(newMemory.getId());
    }

    if (conflict.isComplementary()) {
        UserMemory mergedMemory = memoryRepository.insertMerged(
            conflict.getMergedContent()
        );

        memoryRepository.markSuperseded(conflict.getTargetMemoryId(), mergedMemory.getId());

        vectorStore.upsert(mergedMemory);

        return MemorySaveResult.created(mergedMemory.getId());
    }

    // 5. 无关则新增
    UserMemory newMemory = memoryRepository.insert(candidate);
    String vectorId = vectorStore.upsert(newMemory, embedding);
    memoryRepository.updateVectorId(newMemory.getId(), vectorId);

    memoryLogService.logCreate(newMemory);

    return MemorySaveResult.created(newMemory.getId());
}
```

---

# 17. 删除逻辑伪代码

```java
public Boolean delete(Long userId, Long memoryId) {

    UserMemory memory = memoryRepository.findByUserIdAndId(userId, memoryId);

    if (memory == null || !"ACTIVE".equals(memory.getStatus())) {
        return false;
    }

    memoryRepository.updateStatus(memoryId, "DELETED");

    if (memory.getVectorId() != null) {
        vectorStore.updateStatus(memory.getVectorId(), "DELETED");
    }

    memoryLogService.logDelete(memory);

    return true;
}
```

---

# 18. 自然语言删除逻辑伪代码

```java
public DeleteByIntentResult deleteByIntent(Long userId, String query) {

    List<MemoryHit> hits = memoryService.search(
        MemorySearchRequest.builder()
            .userId(userId)
            .query(query)
            .topK(5)
            .minScore(BigDecimal.valueOf(0.75))
            .build()
    );

    if (hits.isEmpty()) {
        return DeleteByIntentResult.notFound();
    }

    if (hits.size() == 1 && hits.get(0).getFinalScore() > 0.85) {
        delete(userId, hits.get(0).getMemoryId());
        return DeleteByIntentResult.deleted(hits.get(0).getMemoryId());
    }

    return DeleteByIntentResult.needConfirm(hits);
}
```

---

# 19. 定时任务

## 19.1 过期任务

每天凌晨执行：

```java
@Scheduled(cron = "0 0 2 * * ?")
public void expireMemories() {
    memoryService.expireMemories();
}
```

---

## 19.2 低价值清理

每周执行：

```java
@Scheduled(cron = "0 0 3 ? * MON")
public void cleanupLowValueMemories() {
    memoryService.cleanupLowValueMemories();
}
```

---

## 19.3 向量一致性检查

每周执行：

```text
检查 MySQL ACTIVE memory 是否都有 vector_id
检查向量库 ACTIVE vector 是否能回查 MySQL
修复缺失向量
删除孤儿向量
```

---

# 20. application.yml 配置

```yaml
agent:
  memory:
    long-term:
      enabled: true
      vector-store: milvus
      collection-name: user_memory_vector
      top-k: 5
      min-score: 0.72
      max-tokens: 1000
      enable-deduplicate: true
      duplicate-threshold: 0.90
      conflict-threshold: 0.80
      enable-conflict-check: true
      enable-expire-task: true
      enable-low-value-cleanup: true
      low-value-days: 180
      low-value-importance-threshold: 0.30
      cache-enabled: true
      cache-ttl-seconds: 300
```

---

# 21. 安全与隐私规则

## 21.1 用户隔离

所有长期记忆检索必须带：

```text
user_id = 当前用户
status = ACTIVE
```

---

## 21.2 敏感信息规则

默认不自动保存以下信息：

- 身份证号
- 银行卡号
- 精确地址
- 健康信息
- 政治倾向
- 宗教信仰
- 种族民族
- 性生活
- 犯罪记录
- 用户没有明确要求保存的敏感身份属性

---

## 21.3 用户可控

必须支持：

- 查看长期记忆
- 删除长期记忆
- 禁用长期记忆
- 清空长期记忆

---

# 22. 前端管理页面

## 22.1 页面：长期记忆管理

字段展示：

| 字段 | 说明 |
|---|---|
| summary | 记忆摘要 |
| memoryType | 类型 |
| importanceScore | 重要度 |
| status | 状态 |
| createTime | 创建时间 |
| lastAccessTime | 最近使用时间 |

---

## 22.2 操作

支持：

- 搜索
- 按类型过滤
- 删除
- 禁用
- 恢复
- 查看来源会话

---

# 23. Codex 开发任务拆分

## 23.1 第一阶段：数据库和基础接口

### 任务

1. 新增 `user_memory` 表
2. 新增 `user_memory_log` 表
3. 新增 Memory CRUD 接口
4. 新增 MemoryService
5. 新增 MemoryRepository
6. 新增用户隔离校验

### 验收标准

- 可以新增长期记忆
- 可以列表查询长期记忆
- 可以删除长期记忆
- 所有操作必须按 user_id 隔离

---

## 23.2 第二阶段：向量化存储与检索

### 任务

1. 新增 `user_memory_vector` collection
2. 新增 MemoryVectorStore 抽象接口
3. 实现 MilvusMemoryVectorStore
4. 可选实现 QdrantMemoryVectorStore
5. 保存记忆时生成 embedding
6. 检索记忆时按 user_id + status 过滤

### 验收标准

- 保存记忆后向量库有对应数据
- 根据 query 能检索出相关记忆
- 不会召回其他用户的记忆
- DELETED / EXPIRED 记忆不会被召回

---

## 23.3 第三阶段：记忆抽取

### 任务

1. Python Agent Service 新增 `/memory/extract`
2. 增加 Memory Extractor Prompt
3. Java Chat 完成后异步调用抽取
4. shouldSave = true 时保存
5. shouldSave = false 时忽略

### 验收标准

- 用户说“以后统一用 Spring Boot”会写入长期记忆
- 普通一次性问题不会写入长期记忆
- 写入内容简洁、明确、可复用

---

## 23.4 第四阶段：去重、冲突和更新

### 任务

1. 新增相似记忆检索
2. similarity > 0.90 时判定重复
3. 新增 MemoryConflictChecker
4. 支持 DUPLICATE / CONFLICT / COMPLEMENTARY / UNRELATED
5. 冲突时旧记忆 SUPERSEDED
6. 互补时生成合并记忆

### 验收标准

- 重复记忆不会反复新增
- Milvus 改 Qdrant 这种变更会覆盖旧记忆
- Spring Boot + FastAPI 这种互补信息会合并

---

## 23.5 第五阶段：Prompt 集成

### 任务

1. Chat 请求前调用 MemorySearch
2. 取 TopK 相关长期记忆
3. 拼入 Prompt 的 Long-term Memory 区域
4. 控制长期记忆 Token 总量
5. 更新 access_count 和 last_access_time

### 验收标准

- 新会话能召回之前的项目背景
- 回答能自动贴合用户技术栈
- Prompt 不会塞入无关长期记忆

---

## 23.6 第六阶段：删除与生命周期

### 任务

1. 支持用户主动删除
2. 支持自然语言删除
3. 支持 expire_time 自动过期
4. 支持低价值记忆清理
5. 支持向量库状态同步
6. 支持审计日志

### 验收标准

- 用户说“忘掉 Milvus 方案”后不再召回
- 过期记忆不会被检索
- 删除行为有日志
- MySQL 和向量库状态一致

---

# 24. 测试用例

## 24.1 写入测试

输入：

```text
以后这个 Agent 项目后端统一用 Spring Boot。
```

期望：

```text
shouldSave = true
memoryType = technical_decision
content 包含 Spring Boot
```

---

## 24.2 不写入测试

输入：

```text
帮我看一下这个 Java 报错。
```

期望：

```text
shouldSave = false
```

---

## 24.3 检索测试

已有记忆：

```text
用户的 Agent 项目后端统一使用 Spring Boot。
```

用户问题：

```text
这个 Agent 项目后端怎么设计？
```

期望：

```text
检索出 Spring Boot 相关记忆
```

---

## 24.4 覆盖测试

旧记忆：

```text
用户项目向量库使用 Milvus。
```

新输入：

```text
我决定不用 Milvus 了，改成 Qdrant。
```

期望：

```text
旧记忆 status = SUPERSEDED
新记忆 status = ACTIVE
```

---

## 24.5 删除测试

用户输入：

```text
忘掉我之前说的 Qdrant 方案。
```

期望：

```text
相关记忆 status = DELETED
后续检索不再返回
```

---

# 25. 面试表达版本

如果面试官问：

## 25.1 长期记忆存在哪里？

可以回答：

```text
我们采用 MySQL + 向量数据库的双存储方案。MySQL 的 user_memory 表保存记忆原文、类型、状态、来源、重要度、访问次数、过期时间等元数据，方便管理和审计。Milvus 或 Qdrant 保存 memory embedding，用于根据当前问题做语义检索。Redis 只做可选缓存，不作为主存储。
```

---

## 25.2 长期记忆怎么检索？

可以回答：

```text
每次用户发起请求时，系统会先结合多轮上下文做 Query Rewrite，然后对改写后的问题生成 Embedding，在向量数据库中按 user_id 和 ACTIVE 状态过滤检索 TopK 相关记忆。召回后再回查 MySQL 获取记忆原文，并按 vectorScore、importanceScore 和 recencyScore 重新排序，最后拼入 Prompt。
```

---

## 25.3 长期记忆什么时候更新？

可以回答：

```text
长期记忆主要有三个更新时机。第一是每轮对话结束后异步抽取，判断当前对话是否包含长期价值信息；第二是会话摘要更新时，从摘要中抽取项目背景、长期目标和技术决策；第三是用户明确表达长期偏好或技术方案变更时立即更新。更新前会做去重和冲突检测，避免重复记忆和过期记忆污染上下文。
```

---

## 25.4 长期记忆什么时候删除？

可以回答：

```text
删除分为用户主动删除、过期删除、覆盖失效和低价值清理。用户明确要求忘记某条信息时，会将 MySQL 中的记忆标记为 DELETED，并同步更新向量库状态。带 expire_time 的记忆会由定时任务标记为 EXPIRED。被新方案覆盖的旧记忆会标记为 SUPERSEDED。长期未使用且重要度很低的记忆会被定期清理。
```

---

# 26. 最终验收标准

完成本模块后，系统应具备：

- 长期记忆可新增
- 长期记忆可检索
- 长期记忆可删除
- 长期记忆可过期
- 长期记忆可覆盖
- 长期记忆可合并
- 长期记忆支持审计
- 长期记忆按 user_id 严格隔离
- 新会话能召回历史项目背景
- Prompt 只拼入相关 TopK 记忆
- 低价值和过期记忆不会污染上下文

---
# 落地开发确认

1. 第一版只实现长期记忆 MVP：CRUD + 向量检索 + Chat 前召回 + Chat 后抽取 + 基础去重。
2. 技术栈：Spring Boot + MySQL + Milvus + Redis + Python FastAPI。
3. Embedding 模型：BGE。
4. LLM 抽取模型：DeepSeek / 通义千问。
5. 所有长期记忆按 user_id 隔离。
6. 前端不传 userId，后端从登录态获取。
7. MySQL 为主存储，Milvus 只做语义检索。
8. 删除采用软删除。
9. 向量库通过 status 字段过滤 ACTIVE 记忆。
10. 第一版不做完整后台审计页，只记录日志表。
11. 第一版自然语言删除可以先返回候选，不自动删除多条。
12. 第一版冲突合并先做基础规则，复杂合并第二阶段做。
13. Chat 前检索长期记忆 TopK=5，minScore=0.70。
14. Chat 后异步抽取长期记忆，失败不影响主流程。
15. 用户明确说“记住”时立即触发保存。
16. 数据库索引添加：
	{
	idx_user_status(user_id, status)
	idx_user_type_status(user_id, memory_type, status)
	idx_expire_time(status, expire_time)
	idx_source_session(source_session_id)
	idx_vector_id(vector_id)
	}
17. 记忆写入策略：普通对话：异步抽取，失败不影响主流程
				明确记住：同步抽取 + 保存，返回用户确认
				明显临时问题：不进入抽取流程
18. 