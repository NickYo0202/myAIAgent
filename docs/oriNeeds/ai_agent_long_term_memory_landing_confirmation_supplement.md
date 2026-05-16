# 企业级 AI Agent 平台长期记忆模块落地开发确认补充文档

## 1. 文档定位

本文档是对《企业级 AI Agent 平台长期记忆模块完整技术文档》的落地开发补充。

原文档已经覆盖长期记忆模块的总体方案，包括：

- 长期记忆存储架构
- MySQL / PostgreSQL 表结构
- Milvus / Qdrant 向量库设计
- 记忆抽取流程
- 记忆检索流程
- 记忆更新机制
- 去重与冲突检测
- 删除与过期机制
- 审计日志
- 接口设计
- Java 服务设计
- Python Agent Service 设计
- Chat 主流程集成
- Codex 开发任务拆分
- 测试用例

但如果要真正进入开发阶段，还需要进一步确认一些工程细节、业务边界和第一版 MVP 范围。

本文档用于在正式开发前补齐这些确认项，避免 Codex 或开发人员在实现过程中自行猜测技术方案。

---

# 2. 第一版 MVP 范围确认

## 2.1 必须先确认的问题

长期记忆模块功能较多，不建议第一版一次性全部完成。

开发前需要先明确：第一版 MVP 到底包含哪些能力。

## 2.2 建议第一版实现范围

第一版实现以下能力：

1. 长期记忆新增
2. 长期记忆列表查询
3. 长期记忆删除
4. 保存记忆时生成 Embedding
5. 记忆写入向量数据库
6. 用户提问前检索相关长期记忆
7. 检索结果拼入 Prompt
8. Assistant 回复后异步抽取长期记忆
9. 用户明确说“记住 / 以后 / 后续统一”时触发保存
10. 基础去重能力
11. 按 user_id 严格隔离
12. 删除后不再被召回

## 2.4 推荐 MVP 结论

```text
第一版只实现：CRUD + 向量检索 + Chat 前召回 + Chat 后抽取 + 基础去重 + 用户隔离。

复杂冲突检测、自动合并、自然语言多候选删除、低价值清理、完整后台管理页放到第二阶段。
```

---

# 3. 现有项目基础确认

## 3.1 需要确认的基础模块

长期记忆模块不是独立系统，它依赖现有 Agent 平台的用户、会话、消息和模型调用能力。

开发前需要确认当前项目是否已经具备以下模块：

| 模块 | 是否需要确认 | 说明 |
|---|---|---|
| 用户体系 | 是 | 长期记忆必须绑定 user_id |
| 登录鉴权 | 是 | user_id 应从登录态或 JWT 获取 |
| 会话体系 | 是 | 用于 source_session_id |
| 消息表 | 是 | 用于 source_message_id |
| Chat 主流程 | 是 | 需要在 Chat 前检索记忆，Chat 后抽取记忆 |
| 会话摘要 | 建议确认 | 抽取长期记忆时可作为上下文 |
| Embedding 服务 | 是 | 保存和检索长期记忆都需要 |
| 向量数据库 | 是 | Milvus |
| Python Agent Service | 视架构而定 | 如果抽取逻辑放 Python，需要 FastAPI 服务 |
| Redis | 可选 | 第一版可以不强依赖 |

## 3.2 如果基础模块不存在的处理方式

如果项目中还没有完整用户体系、会话体系或消息表，不建议直接开发长期记忆模块。

应先补齐以下最小基础结构：

1. 用户 ID 获取能力
2. 会话 ID 生成和查询能力
3. 用户消息与 AI 回复持久化能力
4. Chat 主流程拦截点
5. Embedding 服务调用能力
6. 向量数据库写入和检索能力

---

# 4. 技术选型确认

## 4.1 需要固定的技术选型

原文档中给出了一些可选方案，但实际开发前必须固定下来。

| 模块 | 可选方案 | 需要确认的问题 | 推荐默认值 |
|---|---|---|---|
| 后端主服务 | Spring Boot / 其他 | 是否统一使用 Spring Boot | Spring Boot |
| 关系型数据库 | MySQL | 主存储使用哪一个 | MySQL |
| 向量数据库 | Milvus | 第一版使用哪一个 | Milvus |
| 缓存 | Redis / 不使用 | 第一版是否启用缓存 | 可选，MVP 可暂不启用 |
| Embedding 模型 | BGE / 本地模型 | 向量维度和中文效果 | BGE |
| LLM 抽取模型 | DeepSeek / 通义千问  / 本地模型 | 用于记忆抽取和冲突判断 | DeepSeek 或通义千问 |
| Java 调 Python | HTTP / gRPC | 服务间通信方式 | HTTP + gRPC |
| 异步任务 | 线程池 / 定时任务 | Chat 后抽取用什么执行 | Java 线程池，后续可换 MQ |
| 部署方式 | 本地 / Docker Compose | 第一版怎么部署 | Docker Compose |

## 4.2 推荐落地约定

```text
本项目第一版使用 Spring Boot + MySQL + Milvus + Python FastAPI。
Embedding 使用 BGE 模型。
长期记忆主数据存储在 MySQL，向量数据存储在 Milvus。
Java 主服务通过 HTTP 调用 Python Agent Service。
Chat 后的长期记忆抽取通过 Java 异步线程池执行，失败不影响主流程。
Redis 第一版不作为强依赖，只预留缓存接口。
```

---

# 5. 数据库设计确认

## 5.1 主键策略

需要确认 `user_memory` 和 `user_memory_log` 的主键生成方式。

可选方案：

1. 数据库自增 ID

推荐：

```text
如果项目已有统一 ID 生成器，则沿用项目规范。
如果没有，MVP 阶段可以使用数据库自增 ID。
```

## 5.2 user_id 类型

需要确认用户 ID 的真实类型。

常见方案：

```text
BIGINT
VARCHAR
UUID
```

推荐：

```text
user_memory.user_id 必须与用户表主键类型保持一致。
```

## 5.3 是否需要增加 scope 字段

原文档主要按 `user_id` 隔离记忆。

但如果用户可能同时维护多个项目、多个 Agent 或多个知识库，只按 `user_id` 可能不够。

例如：

```text
用户的 A 项目使用 Milvus。
```

如果只按 `user_id` 检索，系统可能在 B 项目中错误召回 A 项目的技术选型。

## 5.4 推荐增加字段

建议在 `user_memory` 中增加以下字段：

```sql
scope_type VARCHAR(32) DEFAULT 'USER',
scope_id VARCHAR(128) DEFAULT NULL
```

字段含义：

| 字段 | 说明 |
|---|---|
| scope_type | 记忆作用域，例如 USER / PROJECT / AGENT / SESSION |
| scope_id | 作用域 ID，例如 project_id / agent_id / session_id |

## 5.5 推荐 scope_type 枚举

```text
USER       用户级记忆
PROJECT    项目级记忆
AGENT      Agent 级记忆
SESSION    会话级记忆，通常不作为长期记忆使用
```

## 5.6 MVP 处理建议

如果第一版项目只有一个 Agent 或一个项目，可以暂时只用 `user_id`。

但建议表结构预留 `scope_type` 和 `scope_id`，避免后期改表成本过高。

## 5.7 推荐索引

建议至少增加以下索引：

```sql
CREATE INDEX idx_user_status ON user_memory(user_id, status);
CREATE INDEX idx_user_type_status ON user_memory(user_id, memory_type, status);
CREATE INDEX idx_scope_status ON user_memory(scope_type, scope_id, status);
CREATE INDEX idx_expire_time ON user_memory(status, expire_time);
CREATE INDEX idx_source_session ON user_memory(source_session_id);
CREATE INDEX idx_vector_id ON user_memory(vector_id);
```

## 5.8 metadata 字段确认

原文档使用 `metadata JSON` 字段。

需要确认：

1. 当前数据库是否支持 JSON 类型
2. 是否需要对 metadata 内字段做查询
3. 是否需要兼容 MySQL 5.7 以下版本

推荐：

```text
MVP 阶段保留 metadata 字段，但不依赖 metadata 做核心查询。
```

---

# 6. 记忆类型确认

## 6.1 原文档已有类型

原文档定义了以下 memory_type：

```text
project
preference
constraint
technical_decision
profile
todo
fact
other
```

## 6.2 是否需要扩展

如果本项目主要用于企业级 AI Agent、知识库、面试项目和技术方案沉淀，可能还需要以下类型：

```text
architecture         架构设计
business_rule        业务规则
api_contract         接口约定
coding_style         代码风格
deployment           部署约束
interview_context    面试背景
document_context     文档上下文
```

## 6.3 推荐 MVP 枚举

第一版不建议枚举过多，推荐使用：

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

后续如果发现 `other` 过多，再扩展更细类型。

---

# 7. 记忆写入策略确认

## 7.1 写入触发方式

需要确认每轮对话是否都调用 Memory Extractor。

| 方案 | 说明 | 优点 | 缺点 |
|---|---|---|---|
| 只在用户明确要求时抽取 | 只有“记住 / 以后 / 后续统一”才抽取 | 成本最低 | 长期背景沉淀不足 |

## 7.2 推荐方案

```text
MVP 使用“规则粗筛 + LLM 抽取”。
```

## 7.3 推荐规则

用户消息包含以下表达时，直接进入记忆抽取：

```text
记住
以后
后续
从现在开始
统一用
固定用
我的偏好
我希望你以后
这个项目以后
这个项目固定
不要再
忘掉
```

以下类型内容也建议进入抽取：

```text
项目背景
技术选型
架构决策
长期约束
用户偏好
面试目标
长期任务
```

以下内容不进入抽取：

```text
临时代码报错
一次性命令
今天的临时问题
闲聊
重复确认
无长期价值内容
```

## 7.4 同步与异步规则

推荐：

```text
用户明确说“记住 / 以后 / 后续统一”：同步抽取并保存，保存成功后可以告知用户。
普通对话中的潜在长期信息：异步抽取，失败不影响 Chat 主流程。
明显临时问题：不触发抽取。
```

---

# 8. 记忆抽取 Prompt 与 JSON 解析确认

## 8.1 需要确认的问题

长期记忆抽取依赖 LLM 输出结构化 JSON。

开发前需要确认以下异常处理规则：

1. LLM 输出不是合法 JSON 怎么办？
2. JSON 字段缺失怎么办？
3. memoryType 不在枚举范围内怎么办？
4. importanceScore 和 confidenceScore 的范围是多少？
5. expireTime 使用什么格式？
6. LLM 调用超时怎么办？
7. 抽取失败是否影响用户正常对话？

## 8.2 推荐统一规则

```text
importanceScore: 0.0 - 1.0
confidenceScore: 0.0 - 1.0
expireTime: ISO-8601 格式，例如 2026-05-16T10:00:00
memoryType 非法时降级为 other
JSON 解析失败最多重试 1 次
重试后仍失败则丢弃本次候选记忆并记录日志
抽取失败不影响 Chat 主流程
```

## 8.3 推荐增加 JSON Schema 校验

建议对 MemoryCandidate 做严格校验：

```text
shouldSave 必须存在
shouldSave=false 时，其余字段可以为空
shouldSave=true 时，memoryType 和 content 必须存在
importanceScore 必须在 0.0 - 1.0 之间
confidenceScore 必须在 0.0 - 1.0 之间
content 长度不能超过系统限制
```

---

# 9. Embedding 与向量库确认

## 9.1 需要确认的 Embedding 细节

开发前必须确认：

1. Embedding 模型名称
2. 向量维度
3. 是否支持中文
4. 是否对 query 和 memory 使用同一个模型
5. 是否需要向量归一化
6. 相似度类型使用 COSINE、IP 还是 L2
7. 模型服务是本地部署还是远程 API
8. 模型调用失败是否重试

## 9.2 推荐约定

```text
query 和 memory 使用同一个 Embedding 模型。
中文场景优先使用 BGE 系列模型。
向量维度必须与 Milvus collection schema 保持一致。
相似度推荐使用 COSINE，具体取决于向量模型和向量库配置。
```

## 9.3 向量库 Collection 策略

需要确认是：

1. 所有用户共用一个 collection
2. 每个用户一个 collection
3. 每个项目一个 collection

推荐：

```text
所有用户共用一个 collection，通过 user_id + status + scope_type + scope_id 过滤。
```

不建议每个用户一个 collection，因为后期管理、迁移和扩容成本较高。

## 9.4 Milvus payload / scalar 字段建议

建议 Milvus collection 至少包含：

```text
id
memory_id
user_id
scope_type
scope_id
memory_type
status
importance
embedding
create_time
```

## 9.5 向量写入失败处理

推荐状态流转：

```text
MySQL 先插入记忆，status = PENDING_VECTOR
向量写入成功后，更新 status = ACTIVE，并写入 vector_id
向量写入失败时，保留 PENDING_VECTOR
定时任务扫描 PENDING_VECTOR 重新生成或写入向量
```

这样可以避免 MySQL 已保存但向量库缺失导致的数据不一致问题。

---

# 10. 检索策略确认

## 10.1 检索触发时机

每次用户发送消息，在构建 Prompt 之前执行长期记忆检索。

推荐流程：

```text
用户当前问题
  ↓
获取当前用户 user_id
  ↓
获取当前 scope 信息
  ↓
Query Rewrite
  ↓
生成 Query Embedding
  ↓
向量库检索 TopK
  ↓
按 user_id + status + scope 过滤
  ↓
回查 MySQL 获取原文
  ↓
重排和截断
  ↓
拼入 Prompt
```

## 10.2 推荐默认参数

```yaml
agent:
  memory:
    long-term:
      enabled: true
      top-k: 5
      min-score: 0.70
      max-tokens: 1000
      enable-rerank: false
      enable-cache: false
```

## 10.3 排序公式

MVP 可以使用简单公式：

```text
finalScore = vectorScore * 0.75 + importanceScore * 0.25
```

## 10.4 检索失败处理

如果长期记忆检索失败：

```text
不影响正常 Chat。
记录错误日志。
继续使用当前会话上下文和 RAG Context 回答。
```

## 10.5 记忆与 RAG 的关系

必须明确：

```text
长期记忆用于用户偏好、项目背景、长期约束和个性化上下文。
RAG 知识库用于事实依据、文档内容、制度、接口文档和合同内容。
长期记忆不能替代知识库事实来源。
```

---

# 11. Prompt 拼接规则确认

## 11.1 推荐 Prompt 顺序

```text
System Prompt
Conversation Summary
Long-term Memory
Recent Messages
RAG Context
Tool Results
Current User Query
```

## 11.2 长期记忆模板

```text
【长期记忆】
以下是和当前问题相关的用户长期信息，请在回答时参考。
不要泄露无关记忆，不要把长期记忆当成知识库事实来源。
如果长期记忆与用户当前输入冲突，以用户当前输入为准。

{long_term_memories}
```

## 11.3 冲突优先级

当当前用户输入、当前会话、长期记忆和 RAG 发生冲突时，推荐优先级：

```text
当前用户明确输入 > 当前会话上下文 > RAG 事实依据 > 长期记忆中的偏好和背景
```

如果是用户当前明确修改偏好或技术方案，则应触发长期记忆更新。

## 11.4 是否允许模型显式提到长期记忆

需要确认产品体验。

推荐规则：

```text
普通回答中不主动说“我记得你之前说过”。
只有当用户问“你还记得吗 / 根据之前的设定/之前说过”时，才显式说明参考了长期记忆。
```

---

# 12. 去重与冲突处理确认

## 12.1 基础去重规则

保存新记忆前，先生成 candidate embedding，并在当前用户、当前 scope 下检索相似记忆。

推荐规则：

```text
similarity >= 0.92：认为重复，不新增
0.80 <= similarity < 0.92：可能相关，进入冲突判断
similarity < 0.80：认为无关，新增
```

## 12.2 MVP 冲突处理建议

第一版不建议自动执行复杂合并。

推荐：

```text
重复：不新增，只更新原记忆 update_time 或 importance_score
明显冲突：旧记忆标记 SUPERSEDED，新记忆标记 ACTIVE
互补信息：第一版可直接新增，第二版再做自动合并
不确定关系：新增或进入人工确认，MVP 可先新增
```

# 13. 删除、失效与恢复确认

## 13.1 删除类型

需要支持：

1. 用户主动删除
2. 用户清空全部长期记忆
3. 过期失效
4. 被新记忆覆盖失效
5. 低价值记忆清理
6. 管理员删除

## 13.2 MVP 删除策略

推荐：

```text
MySQL 使用软删除：status = DELETED
向量库同步更新 status = DELETED
检索时强制过滤 status = ACTIVE
```

如果向量库不方便更新 payload，则可以物理删除向量。

## 13.3 自然语言删除规则

例如用户输入：

```text
忘掉我之前说的 Milvus 方案。
```

推荐处理：

```text
先识别删除意图
再检索相关长期记忆
如果只有一条高置信命中，则删除
如果命中多条或置信度不足，则返回候选项让用户确认
```

## 13.4 清空记忆规则

用户执行“清空所有长期记忆”时，建议必须二次确认。

执行方式：

```text
将当前用户所有 ACTIVE 记忆标记为 DELETED
同步向量库状态
写入审计日志
```

## 13.5 是否支持恢复

MVP 可以不做恢复功能，但表设计保留恢复可能性。

推荐：

```text
第一版：不提供前端恢复入口。
后端保留 status 和日志，方便后续扩展恢复功能。
```

---

# 14. 安全、隐私与权限确认

## 14.1 user_id 来源

接口文档中示例请求直接传 `userId`，但真实开发中不能信任前端传入的 userId。

推荐：

```text
普通用户请求中，user_id 必须从登录态 / JWT / SecurityContext 中获取。
前端不直接传 userId。
```

## 14.2 权限规则

必须满足：

```text
普通用户只能查看、检索、删除自己的长期记忆。
管理员查看他人记忆必须走独立权限控制和审计。
Python Agent Service 不直接暴露给公网。
Java 调 Python 需要内部鉴权或内网隔离。
```

## 14.3 敏感信息规则

默认不自动保存以下内容：

```text
身份证号
银行卡号
精确地址
健康信息
政治倾向
宗教信仰
种族民族
性生活
犯罪记录
用户没有明确要求保存的敏感身份属性
```

## 14.4 用户可控能力

至少需要支持：

```text
查看长期记忆
删除长期记忆
关闭长期记忆写入
关闭长期记忆召回
清空长期记忆
```

## 14.5 关闭长期记忆后的行为

需要确认关闭开关的含义。

推荐拆成两个开关：

```text
enable_memory_write：是否允许写入新长期记忆
enable_memory_recall：是否允许在回答前召回长期记忆
```

这样用户可以选择只停止写入，但仍使用历史记忆；也可以完全关闭记忆能力。

---

# 15. 前端管理页面确认

## 15.1 MVP 页面字段

第一版长期记忆管理页建议展示：

| 字段 | 说明 |
|---|---|
| summary | 记忆摘要 |
| memoryType | 记忆类型 |
| status | 状态 |
| importanceScore | 重要度 |
| createTime | 创建时间 |
| lastAccessTime | 最近使用时间 |

## 15.2 MVP 操作

第一版建议支持：

```text
列表查询
按类型过滤
按关键词搜索
删除单条记忆
清空全部记忆
```

---

# 16. 异步任务与一致性确认

## 16.1 涉及的异步任务

长期记忆模块至少涉及以下异步任务：

1. Chat 后抽取长期记忆
2. 生成 Embedding
3. 写入向量库
4. PENDING_VECTOR 补偿任务
5. 过期记忆清理
6. 低价值记忆清理
7. MySQL 与向量库一致性检查

## 16.2 MVP 异步方案

推荐：

```text
Chat 后抽取使用 Java 线程池。
定时任务使用 Spring Scheduler。
暂不引入 MQ。
```

## 16.3 失败处理

必须定义以下失败场景：

| 场景 | 推荐处理 |
|---|---|
| LLM 抽取失败 | 记录日志，不影响 Chat |
| JSON 解析失败 | 重试 1 次，仍失败则丢弃 |
| MySQL 保存失败 | 返回保存失败或记录异常 |
| Embedding 失败 | 记忆保持 PENDING_VECTOR |
| 向量库写入失败 | 记忆保持 PENDING_VECTOR，等待补偿 |
| 向量库检索失败 | 不使用长期记忆，继续 Chat |
| 删除时向量库更新失败 | MySQL 先 DELETED，补偿任务同步向量状态 |

## 16.4 一致性检查

建议每周执行一次：

```text
检查 MySQL ACTIVE 记忆是否都有 vector_id
检查向量库 ACTIVE vector 是否能回查 MySQL
修复缺失向量
删除或禁用孤儿向量
修复 MySQL 与向量库 status 不一致问题
```

---

# 17. 接口确认

## 17.1 Memory CRUD 接口

需要确认最终接口是否由 Java 主服务对外提供。

推荐：

```text
所有对外 API 由 Spring Boot 提供。
Python Agent Service 只提供内部模型能力，例如 memory extract、conflict check、embedding。
```

## 17.2 推荐对外接口

```http
GET /api/memory/list
POST /api/memory/save
DELETE /api/memory/{memoryId}
POST /api/memory/search
POST /api/memory/clear
POST /api/memory/settings
```

## 17.3 推荐内部接口

```http
POST /internal/memory/extract
POST /internal/memory/conflict-check
POST /internal/embedding
```

## 17.4 userId 处理规则

对外接口：

```text
不允许前端传 userId 控制数据范围。
后端从登录态中获取当前 userId。
```

内部接口：

```text
Java 主服务可以向 Python 内部服务传 userId，但 Python 不做最终权限判断。
最终权限判断在 Java 主服务完成。
```

---

# 18. 配置项确认

## 18.1 推荐 application.yml

```yaml
agent:
  memory:
    long-term:
      enabled: true
      write-enabled: true
      recall-enabled: true
      vector-store: milvus
      collection-name: user_memory_vector
      top-k: 5
      min-score: 0.70
      max-tokens: 1000
      enable-query-rewrite: true
      enable-rerank: false
      enable-cache: false
      cache-ttl-seconds: 300
      enable-deduplicate: true
      duplicate-threshold: 0.92
      related-threshold: 0.80
      enable-conflict-check: false
      enable-expire-task: true
      enable-low-value-cleanup: false
      low-value-days: 180
      low-value-importance-threshold: 0.30
      pending-vector-retry-enabled: true
      pending-vector-retry-cron: "0 0/10 * * * ?"
```

## 18.2 MVP 配置建议

```text
rerank 第一版关闭。
cache 第一版关闭或只预留接口。
conflict-check 第一版可以关闭。
low-value-cleanup 第一版可以关闭。
pending-vector-retry 建议开启。
```

---

# 19. 测试用例补充

原文档已有基础测试用例，落地开发还需要补充以下测试。

## 19.1 用户隔离测试

场景：

```text
用户 A 保存“项目使用 Milvus”。
用户 B 提问“项目使用什么向量库”。
```

期望：

```text
用户 B 不会召回用户 A 的记忆。
```

## 19.2 Scope 隔离测试

场景：

```text
同一用户的项目 A 使用 Milvus。
同一用户的项目 B 使用 Qdrant。
用户在项目 B 中提问向量库方案。
```

期望：

```text
只召回项目 B 的 Qdrant 记忆。
```

## 19.3 删除后不召回测试

场景：

```text
用户删除一条 ACTIVE 记忆。
再次提问相关问题。
```

期望：

```text
被删除记忆不再出现在检索结果中。
```

## 19.4 EXPIRED 不召回测试

场景：

```text
记忆 expire_time 已过期，定时任务执行后 status = EXPIRED。
```

期望：

```text
检索时不会返回该记忆。
```

## 19.5 SUPERSEDED 不召回测试

场景：

```text
旧记忆“向量库使用 Milvus”被新记忆“向量库改为 Qdrant”覆盖。
```

期望：

```text
只召回 Qdrant，新问题不再召回 Milvus。
```

## 19.6 LLM 非法 JSON 测试

场景：

```text
Memory Extractor 返回非 JSON 内容。
```

期望：

```text
系统重试 1 次。
仍失败则丢弃本次候选记忆并记录日志。
Chat 主流程不受影响。
```

## 19.7 向量库失败测试

场景：

```text
MySQL 保存成功，但 Milvus 写入失败。
```

期望：

```text
记忆状态为 PENDING_VECTOR。
补偿任务后成功写入向量并变为 ACTIVE。
```

## 19.8 Prompt Token 超限测试

场景：

```text
召回多条长期记忆，总 token 超过 max-tokens。
```

期望：

```text
按 finalScore 从高到低截断。
Prompt 中只保留最相关记忆。
```

## 19.9 敏感信息不保存测试

场景：

```text
用户说出身份证号、银行卡号、精确地址等敏感信息，但没有明确要求保存。
```

期望：

```text
shouldSave = false。
不写入长期记忆。
```

## 19.10 关闭记忆测试

场景：

```text
用户关闭长期记忆写入。
继续对话中出现长期偏好。
```

期望：

```text
不再保存新长期记忆。
```

---

# 20. Codex 开发前最终确认清单

正式让 Codex 开发前，建议先确认以下问题。

## 20.1 产品范围

- [ ] 第一版是否只做 MVP？
- [ ] 是否第一版就做前端管理页？
- [ ] 是否第一版就做自然语言删除？
- [ ] 是否第一版就做自动合并和冲突覆盖？
- [ ] 是否第一版支持清空全部记忆？

## 20.2 技术选型

- [ ] 后端是否使用 Spring Boot？
- [ ] 数据库使用 MySQL 还是 PostgreSQL？
- [ ] 向量库使用 Milvus 还是 Qdrant？
- [ ] Embedding 模型使用哪个？
- [ ] LLM 抽取模型使用哪个？
- [ ] Java 和 Python 服务如何通信？
- [ ] 是否使用 Redis？

## 20.3 数据模型

- [ ] user_id 类型是什么？
- [ ] 主键生成方式是什么？
- [ ] 是否增加 scope_type / scope_id？
- [ ] 是否需要 tenant_id？
- [ ] memory_type 枚举是否够用？
- [ ] metadata 是否第一版使用？

## 20.4 检索策略

- [ ] topK 默认多少？
- [ ] minScore 默认多少？
- [ ] 是否启用 Query Rewrite？
- [ ] 是否启用 Rerank？
- [ ] 长期记忆最多占多少 tokens？
- [ ] 长期记忆和 RAG 谁优先？

## 20.5 写入策略

- [ ] 每轮都抽取，还是规则粗筛后抽取？
- [ ] 用户明确说“记住”时是否同步保存？
- [ ] 普通对话是否异步抽取？
- [ ] 抽取失败是否影响 Chat？
- [ ] 是否启用基础去重？

## 20.6 删除和隐私

- [ ] 删除是软删除还是物理删除？
- [ ] 向量库删除是更新 status 还是物理删除？
- [ ] 是否支持恢复？
- [ ] 清空记忆是否需要二次确认？
- [ ] 敏感信息如何识别？
- [ ] 用户是否可以关闭写入和召回？

---

# 21. 建议写入项目文档的最终落地约定

如果暂时没有其他特殊业务要求，建议直接采用以下落地约定。

```text
1. 第一版实现长期记忆 MVP，不一次性实现全部高级能力。
2. 技术栈使用 Spring Boot + MySQL + Milvus + Python FastAPI。
3. Embedding 使用 BGE 模型。
4. LLM 抽取模型使用 DeepSeek 或通义千问。
5. MySQL 是长期记忆主存储，Milvus 只负责语义检索。
6. 所有长期记忆必须按 user_id 隔离。
7. 表结构预留 scope_type 和 scope_id，用于后续项目级 / Agent 级记忆隔离。
8. 前端不传 userId，后端从登录态 / JWT 中获取当前用户 ID。
9. 删除采用软删除，status = DELETED。
10. 向量库通过 status = ACTIVE 过滤可召回记忆。
11. Chat 前检索长期记忆，默认 topK = 5，minScore = 0.70。
12. 长期记忆拼入 Prompt 的最大 token 数为 1000。
13. Chat 后异步抽取长期记忆，失败不影响主流程。
14. 用户明确说“记住 / 以后 / 后续统一”时立即触发保存。
15. MVP 阶段启用基础去重，相似度 >= 0.92 认为重复。
16. MVP 阶段暂不启用复杂自动合并。
17. MySQL 先保存 PENDING_VECTOR，向量写入成功后改为 ACTIVE。
18. 定时任务补偿 PENDING_VECTOR 记忆。
19. 敏感信息默认不自动保存。
20. 用户必须可以查看、删除、关闭和清空长期记忆。
```

---

# 22. 可直接给 Codex 的开发提示词

下面这段可以直接追加到 Codex 任务中。

```text
请基于现有《企业级 AI Agent 平台长期记忆模块完整技术文档》和本补充文档，先实现长期记忆 MVP。

第一版只实现以下能力：
1. user_memory 和 user_memory_log 表；
2. Memory CRUD 接口；
3. 保存长期记忆时生成 Embedding；
4. 写入 Milvus；
5. Chat 请求前按 user_id + status + scope 检索长期记忆；
6. 将 TopK 长期记忆拼入 Prompt；
7. Chat 回复后异步抽取长期记忆；
8. 用户明确说“记住 / 以后 / 后续统一”时触发保存；
9. similarity >= 0.92 时判定重复，不新增；
10. 删除采用软删除，并同步更新向量状态；
11. 抽取失败、向量库失败不能影响 Chat 主流程；
12. 增加 PENDING_VECTOR 状态和补偿任务。

暂不实现：
1. 复杂记忆自动合并；
2. 完整前端审计后台；
3. 低价值记忆自动清理；
4. 多候选自然语言删除的自动决策；
5. 复杂 rerank 模型。

开发时不要让前端直接传 userId 控制数据范围，必须从登录态 / JWT / SecurityContext 获取当前用户 ID。
所有查询、删除、检索都必须强制 user_id 隔离。
```

---

# 24. 推荐开发顺序

## 阶段一：基础表和 CRUD

1. 创建 `user_memory` 表
2. 创建 `user_memory_log` 表
3. 增加 Memory 实体类
4. 增加 MemoryRepository
5. 增加 MemoryService
6. 增加新增、列表、删除接口
7. 增加 user_id 权限隔离

## 阶段二：向量化与检索

1. 创建 Milvus collection
2. 增加 MemoryVectorStore 抽象
3. 实现 MilvusMemoryVectorStore
4. 保存记忆时生成 embedding
5. 写入向量库
6. 搜索时按 user_id + status + scope 过滤
7. 回查 MySQL 获取原文

## 阶段三：Chat 主流程集成

1. Chat 请求前调用 memorySearch
2. 召回 TopK 长期记忆
3. 拼入 Prompt
4. 控制 maxTokens
5. 更新 access_count 和 last_access_time

## 阶段四：记忆抽取

1. Python Agent Service 实现 `/internal/memory/extract`
2. 增加 Memory Extractor Prompt
3. Java Chat 回复后异步调用抽取
4. shouldSave=true 时保存
5. JSON 解析失败时重试和记录日志

## 阶段五：去重与删除

1. 保存前检索相似记忆
2. similarity >= 0.92 时不新增
3. 删除时 MySQL status = DELETED
4. 同步更新向量库 status
5. 删除后不再被召回

## 阶段六：补偿与稳定性

1. 增加 PENDING_VECTOR 状态
2. 增加向量写入失败重试
3. 增加定时补偿任务
4. 增加一致性检查任务
5. 补充异常和日志

---

# 25. 最终验收标准补充

完成本文档约定的 MVP 后，系统应满足：

1. 用户可以新增长期记忆。
2. 用户可以查看自己的长期记忆。
3. 用户可以删除自己的长期记忆。
4. 删除后的记忆不会被召回。
5. 新保存的长期记忆会写入 MySQL。
6. 新保存的长期记忆会写入 Milvus。
7. 向量写入失败不会导致主流程失败。
8. PENDING_VECTOR 记忆可以被补偿任务修复。
9. 用户新开会话后，可以召回历史项目背景。
10. 不同用户之间长期记忆严格隔离。
11. Prompt 中只拼入和当前问题相关的 TopK 记忆。
12. 普通一次性问题不会写入长期记忆。
13. 用户明确说“以后统一用 Spring Boot”时会写入长期记忆。
14. 重复记忆不会反复新增。
15. 敏感信息默认不会自动保存。
16. 抽取失败不会影响 Chat 正常回答。
17. Milvus 检索失败不会影响 Chat 正常回答。
18. 用户可以关闭长期记忆写入。
19. 用户可以关闭长期记忆召回。
20. 所有 Memory API 都不能越权访问其他用户数据。
