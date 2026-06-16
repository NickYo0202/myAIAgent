# 对话链路流程图与模型调用位置说明

本文档说明当前 `AI_agent` 项目的真实对话链路，包括 query rewrite、RAG 检索、BGE embedding、Milvus、BM25、DeepSeek、Qwen 的调用位置。

## 1. 对话链路流程图

```mermaid
flowchart TD
    A["前端 frontend<br/>用户输入消息"] --> B["Nginx :8080<br/>/api/chat/send"]
    B --> C["chat-service<br/>ChatController.send()"]

    C --> D["保存用户消息<br/>ChatMemoryStore / sessions.json"]
    D --> E["取最近 10 条消息<br/>recentMessages(session, 10)"]

    E --> F["QueryRewriteService.rewrite()"]

    F --> G{"是否需要 query rewrite?"}

    G -->|独立事实问题<br/>如 电话/最新项目/几个项目| H["不改写<br/>rewrittenQuery = 原问题"]

    G -->|短问题或追问<br/>如 他/这个/刚才/继续/还有| I["LLM 改写<br/>DeepSeek -> Qwen<br/>失败回退规则拼接"]

    H --> J["KnowledgeAnswerRouter.answer()"]
    I --> J

    J --> K["HTTP 调用 rag-service<br/>POST /api/rag/query"]

    K --> L["rag-service<br/>RagController.query()"]

    L --> M["构造 RetrieveRequest<br/>topK 默认 5<br/>vectorTopN=20<br/>keywordTopN=20"]

    M --> N["KnowledgeBase.retrieve()"]

    N --> O["问题扩展 expandQuery()<br/>补充 项目经历/联系方式/技能 等关键词"]

    O --> P["BGE Embedding<br/>BgeEmbeddingModel.embed(query)"]
    P --> Q["Milvus 向量检索<br/>MilvusVectorStore.search()"]

    O --> R["本地 BM25 检索<br/>Bm25Index.search()"]

    Q --> S["合并召回结果"]
    R --> S

    S --> T["分数融合<br/>denseWeight=0.65<br/>bm25Weight=0.35"]

    T --> U["过滤低分结果<br/>RAG_MIN_SCORE=0.65"]
    U --> V["返回 topK chunks"]

    V --> W["ResumeAnswerIntent.detect()"]

    W --> X{"问题类型"}

    X -->|最新项目| X1["LATEST_PROJECT<br/>按项目结束时间排序"]
    X -->|有哪些项目| X2["LIST_PROJECTS<br/>枚举项目清单"]
    X -->|几个项目| X3["COUNT_PROJECTS<br/>统计项目数量"]
    X -->|几段工作经历| X4["COUNT_WORK_EXPERIENCE<br/>统计工作经历"]
    X -->|电话/邮箱| X5["CONTACT_INFO<br/>抽取联系方式"]
    X -->|技能| X6["SKILL_SUMMARY<br/>抽取技能"]
    X -->|普通问题| X7["GENERIC_KB_ANSWER<br/>基于检索 chunk 回答"]

    X1 --> Y["RagAnswerGenerator.generate()"]
    X2 --> Y
    X3 --> Y
    X4 --> Y
    X5 --> Y
    X6 --> Y
    X7 --> Y

    Y --> Z{"RAG_ANSWER_MODE"}

    Z -->|默认 extractive| ZA["本地确定性/抽取式回答<br/>不调用大模型"]
    Z -->|llm| ZB["调用 DeepSeek Chat Completion"]
    ZB --> ZC{"DeepSeek 成功?"}
    ZC -->|是| ZD["使用 DeepSeek 回答"]
    ZC -->|否| ZE["调用 Qwen Chat Completion"]
    ZE --> ZF{"Qwen 成功?"}
    ZF -->|是| ZG["使用 Qwen 回答"]
    ZF -->|否| ZA

    ZA --> AA["GroundingChecker<br/>检查答案是否有来源依据"]
    ZD --> AA
    ZG --> AA

    AA --> AB{"是否通过 grounding?"}

    AB -->|通过| AC["返回 answer + sources"]
    AB -->|失败| AD["返回：根据当前知识库资料，暂未查询到相关信息"]

    AC --> AE["chat-service 接收 RAG 答案"]
    AD --> AE

    AE --> AF{"RAG 是否返回有效 sources?"}

    AF -->|有 sources| AG["保存助手消息<br/>metadata.rewrittenQuery"]
    AF -->|无 sources| AH["返回固定拒答<br/>不知道。当前知识库中没有找到依据"]

    AG --> AI["前端展示助手消息 + 时间"]
    AH --> AI
```

## 2. 模型调用位置说明

当前默认配置下，对话链路里实际会调用：

```text
BGE embedding 模型：
- 导入文档时调用，用于生成 chunk 向量
- 查询时调用，用于生成 query 向量

Milvus：
- 保存 chunk 向量
- 查询相似 chunk

BM25：
- 本地 Java 关键词检索
- 不属于大模型，是传统检索算法
```

DeepSeek / Qwen 在当前 RAG 和 Query Rewrite 里是可选调用：

```text
Query Rewrite：
- 规则先判断是否需要改写。
- 独立事实题、完整问题、简历确定性问题直接跳过。
- 指代、省略、短追问、上下文依赖问题调用 DeepSeek。
- DeepSeek 失败后降级 Qwen。
- 两个模型都失败时回退规则改写；不写入真实 API Key 时默认会走此回退。
- LLM JSON 输出字段：originalQuery、rewrittenQuery、changed、confidence、reason。
```

相关配置位于 `chat-service/src/main/resources/application.yml`：

```yaml
agent:
  query-rewrite:
    enabled: true
    primary-provider: deepseek
    fallback-provider: qwen
    max-history-messages: 10
    max-rewritten-length: 160
    timeout-seconds: 8
```

Query Rewrite API：

```text
POST /api/query/rewrite
返回 rewrittenQuery、changed、strategy、confidence、reason、latencyMs。

GET /api/query/rewrite/metrics
返回 rewrite_total、rewrite_changed_total、rewrite_skipped_total、rewrite_failed_total、
rewrite_hit_total、rewrite_hit_rate、retrieval_success_rate、rewrite_latency_avg_ms。
```

```text
RAG_ANSWER_MODE=extractive  默认
=> 不调用 DeepSeek / Qwen，使用本地确定性回答

RAG_ANSWER_MODE=llm
=> 先调用 DeepSeek
=> DeepSeek 失败再调用 Qwen
=> 都失败则回退本地抽取式回答
```

## 3. 当前默认对话链路总结

当前默认对话不是把用户问题直接丢给 DeepSeek 或 Qwen，而是：

```text
用户问题
→ chat-service
→ query rewrite
→ rag-service
→ BGE + Milvus + BM25 检索
→ 本地确定性/抽取式回答
→ grounding check
→ 返回答案
```

这样设计的原因是让知识库问答更稳定，尤其是“最新项目、几个项目、电话是多少”这类事实问题，不依赖大模型自由发挥。

## 4. 相关源码位置

```text
chat-service/src/main/java/com/example/agentplatform/chat/ChatController.java
- ChatController.send()
- QueryRewriteService
- KnowledgeAnswerRouter

rag-service/src/main/java/com/example/agentplatform/rag/RagApplication.java
- RagController.query()
- KnowledgeBase.retrieve()
- BgeEmbeddingModel
- Bm25Index
- RagAnswerGenerator
- ResumeAnswerIntent
- GroundingChecker
```
