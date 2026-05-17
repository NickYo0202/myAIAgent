# Redis 缓存技术亮点与面试问答

## 一、项目技术亮点

### 1. Redis 只做缓存，不做主存储

本项目没有把 Redis 当数据库使用。Chat 会话、知识库文档、知识库切片、长期记忆仍然持久化在 MySQL，向量数据仍然写入 Milvus。

Redis 的定位是：

- 缓存最近会话上下文，减少重复读取和计算。
- 缓存 RAG embedding 和检索结果，降低 BGE 与向量检索压力。
- 缓存长期记忆检索结果，提高用户画像和偏好召回速度。
- 用 Redisson 做会话级锁，防止同一会话并发生成导致消息顺序错乱。

这样设计的好处是：Redis 挂了不会导致核心数据丢失，最多是缓存失效，系统可以回退到 MySQL、Milvus、BGE 主链路继续运行。

### 2. 配置集中到 Spring Boot，便于后续接 Nacos

Redis 连接信息和所有 TTL 都放到了 Spring Boot `application.yml`：

- `spring.data.redis.host`
- `spring.data.redis.port`
- `spring.data.redis.password`
- `spring.data.redis.database`
- `agent.redis.enabled`
- `agent.redis.env`
- `agent.redis.ttl-jitter-ratio`
- `agent.redis.session.*`
- `agent.redis.rag.*`
- `agent.redis.memory.*`
- `agent.redis.version.*`

业务代码不直接读 Redis TTL 环境变量，而是通过 `AgentRedisProperties` 获取配置。以后接入 Nacos 时，只需要把这些配置迁移到配置中心，代码不需要再改。

### 3. Redis key 有统一命名规范

所有 key 都通过 `AgentRedisKeys` 生成，统一前缀为：

```text
agent:{env}:...
```

例如：

```text
agent:dev:chat:session:{sessionId}:recent
agent:dev:chat:session:{sessionId}:summary
agent:dev:chat:session:{sessionId}:state
agent:dev:lock:chat:session:{sessionId}
agent:dev:embedding:{model}:{textHash}
agent:dev:rag:result:{kbId}:{kbVersion}:{queryHash}
agent:dev:kb:version:{kbId}
agent:dev:memory:search:{userId}:{memoryVersion}:{queryHash}
agent:dev:memory:version:{userId}
```

这样可以避免不同环境、不同业务模块的 key 混在一起，也方便排查线上问题。

### 4. 使用版本号做缓存失效

RAG 和长期记忆都没有采用批量扫描删除 key 的方式，而是使用版本号失效。

RAG：

- 检索缓存 key 中包含 `kbVersion`。
- 文档上传或删除后递增 `kbVersion`。
- 旧缓存不会再被新请求命中，等 TTL 到期自动清理。

长期记忆：

- 检索缓存 key 中包含 `memoryVersion`。
- 新增、删除、清空记忆后递增 `memoryVersion`。
- 旧检索缓存自然失效。

这种方式比 `KEYS` 或大范围删除更安全，避免 Redis 在数据量大时被阻塞。

### 5. 缓存 TTL 支持抖动，避免缓存雪崩

项目新增 `AgentRedisTtl`，会根据配置的 `ttl-jitter-ratio` 给 TTL 增加随机抖动。

例如配置 TTL 为 1800 秒，抖动比例 0.1，则实际 TTL 会在大约 1620 到 1980 秒之间。

这样可以避免大量 key 在同一时间过期，导致请求同时打到 MySQL、Milvus 或 BGE。

### 6. Chat 会话迁移到 MySQL

之前普通聊天记录主要依赖本地 JSON 文件。现在新增 MyBatis Mapper，把会话和消息保存到 MySQL：

- `chat_session`
- `chat_message`

服务启动时如果 MySQL 中还没有会话，并且历史 `sessions.json` 存在，会做一次兼容导入。

这样解决了两个问题：

- 容器重启后聊天记录不会因为本地文件丢失而不可控。
- 后续做用户隔离、会话查询、分页、审计更容易扩展。

### 7. Redisson 会话锁防止并发生成

`/api/chat/send` 现在会尝试获取会话级锁：

```text
agent:{env}:lock:chat:session:{sessionId}
```

如果同一个 session 正在生成回答，新的请求会返回：

```text
当前会话正在生成中，请稍后再试
```

这样可以避免同一会话同时进入两次生成逻辑，导致用户消息、助手消息顺序错乱。

### 8. RAG 只缓存检索，不缓存最终回答

项目缓存了：

- embedding 结果
- retrieve 检索结果

但没有缓存最终回答。

原因是最终回答可能受 prompt、grounding、模型版本、对话上下文影响。如果直接缓存最终回答，知识库更新后容易返回旧答案。

缓存 retrieve 结果更稳妥：既能减少重复 embedding 和向量检索开销，又保留回答阶段的灵活性。

### 9. Redis 异常 fail-open

Redis 读写都做了异常兜底。缓存失败时：

- Chat 仍然走 MySQL 和 RAG。
- RAG 仍然走 BGE、Milvus、本地 BM25。
- 长期记忆仍然走 MySQL、Milvus。

这体现了缓存组件的正确定位：提升性能，不破坏主流程可用性。

## 二、关键实现说明

### Chat 链路

1. 用户调用 `/api/chat/send`。
2. 后端根据 `sessionId` 获取或创建会话。
3. 尝试获取 Redisson 会话锁。
4. 写入用户消息。
5. Query Rewrite 判断是否需要改写问题。
6. 长期记忆检索优先查 Redis，未命中再查 Milvus/MySQL。
7. RAG 知识库回答优先。
8. 如果知识库没有依据，但长期记忆有内容，则调用 DeepSeek/Qwen。
9. 写入助手消息。
10. 保存会话到 MySQL。
11. 更新 Redis recent、summary、state。
12. Chat 后异步抽取长期记忆。

### RAG 链路

1. 用户上传文档。
2. 后端解析 PDF/DOCX/TXT/Markdown。
3. 按结构化 chunk 策略切片。
4. 调用 embedding，优先走 Redis embedding cache。
5. 写入 Milvus 向量库。
6. 文档和 chunk 元数据写入 MySQL。
7. 上传成功后递增 `kbVersion`。
8. 用户检索时，先根据 `kbVersion + queryHash` 查 Redis retrieve cache。
9. 未命中则走 dense 检索、BM25、本地 rerank 融合排序。
10. 检索结果写入 Redis，等待下次复用。

### 长期记忆链路

1. 用户手动保存记忆或 Chat 后抽取记忆。
2. 记忆内容写入 MySQL。
3. 生成向量并写入 Milvus。
4. 新增成功后递增 `memoryVersion`。
5. 用户提问时，长期记忆检索先查 Redis。
6. 未命中则走向量检索和 MySQL 回表。
7. 检索结果写入 Redis。
8. 删除或清空记忆后递增 `memoryVersion`，旧缓存自然失效。

## 三、开发中遇到的问题与解决方式

### 问题 1：本机 Maven 版本太低

本机 Maven 是 3.3.9，但项目使用的 `maven-compiler-plugin 3.13.0` 要求 Maven 3.6.3 以上。

解决方式：

- 使用 Docker Maven 容器验证。
- 镜像使用 `maven:3.9.9-eclipse-temurin-17`。
- 继续挂载项目目录和本机 `.m2` 缓存。
- Maven settings 仍然使用项目里的阿里云镜像配置。

### 问题 2：并行 Maven 打包写 `.m2` 出现冲突

并行执行 chat/rag 打包时，两个 Maven 容器同时写本机 `.m2`，导致某个插件 tracking file 写入失败。

解决方式：

- 单元测试可以并行跑。
- 打包阶段改为单独重跑失败模块。
- 最终 chat-service 和 rag-service 都打包成功。

### 问题 3：Jackson 反序列化 package-private record 不稳定

项目很多 DTO 是同一个 Java 文件中的 package-private record。直接把 Redis JSON 反序列化成 `List<ChunkHit>` 或 `List<LongTermMemoryHit>` 可能受可见性影响。

解决方式：

- Redis 读取时先反序列化成 `List<Map<String,Object>>`。
- 再手动组装成业务 record。
- 这样避免 Jackson 反射访问 package-private 构造器失败。

### 问题 4：Redis 不能影响主链路

缓存读写失败如果向上抛异常，会导致 Redis 短暂不可用时 Chat、RAG、Memory 都失败。

解决方式：

- Redis 读写都捕获异常。
- 异常时返回空缓存或跳过写缓存。
- 主链路继续走 MySQL、Milvus、BGE。

## 四、面试问答

### Q1：你这个项目为什么要引入 Redis？

主要是为了解决三个问题：

第一，Chat 对话会频繁读取最近消息、摘要和状态，如果每次都从数据库加载会有额外开销。

第二，RAG 检索中 embedding 和向量检索成本比较高，重复问题可以通过缓存降低延迟。

第三，长期记忆检索也会频繁根据用户问题做向量召回，适合缓存短时间内的检索结果。

所以我把 Redis 定位成缓存和锁，不作为主存储。

### Q2：Redis 挂了系统还能用吗？

能用。Redis 在这个项目里不是事实数据源。

Chat 记录在 MySQL，知识库元数据在 MySQL，向量在 Milvus，embedding 可以调用 BGE。Redis 挂了之后只是缓存失效，系统会回退到主链路。

代码里 Redis 读写都做了 try-catch，失败时不会阻断业务流程。

### Q3：为什么不把最终 RAG 回答缓存起来？

因为最终回答受很多因素影响，比如 prompt、grounding、模型版本、上下文和知识库更新。

如果缓存最终回答，文档更新后可能还返回旧答案。我的做法是缓存 embedding 和 retrieve 结果，不缓存最终回答。

这样既能减少重复 embedding 和检索，又能保证回答阶段仍然根据当前策略生成。

### Q4：RAG 缓存怎么失效？

我用了版本号方案。

检索缓存 key 里包含 `kbVersion`：

```text
rag:result:{kbId}:{kbVersion}:{queryHash}
```

每次上传或删除文档后，递增：

```text
kb:version:{kbId}
```

这样新请求会使用新的版本号，自然不会命中旧缓存。旧 key 不需要立刻删除，等 TTL 到期自动清理。

### Q5：长期记忆缓存怎么失效？

长期记忆也用了版本号。

检索缓存 key 里包含 `memoryVersion`：

```text
memory:search:{userId}:{memoryVersion}:{queryHash}
```

当用户新增、删除或清空记忆后，递增：

```text
memory:version:{userId}
```

这样可以避免记忆变更后继续命中过期结果。

### Q6：为什么不用 `KEYS` 扫描删除旧缓存？

因为 `KEYS` 在生产环境风险比较大，key 多的时候会阻塞 Redis。

版本号失效更轻量，只需要递增一个版本 key，不需要扫描和删除大量 key。旧缓存靠 TTL 自动过期。

### Q7：为什么所有 TTL 都要放配置文件？

TTL 是运行参数，不应该硬编码。

不同环境的访问量和缓存策略不一样，比如开发环境 TTL 可以短一点，生产环境可以长一点。把 TTL 放到 Spring Boot 配置里，后续接 Nacos 后可以集中管理。

### Q8：TTL 抖动有什么用？

如果大量 key 使用相同 TTL，它们可能在同一时间过期。过期后请求会同时打到数据库、向量库或 embedding 服务，造成瞬时压力。

TTL 抖动就是给过期时间加一点随机偏移，让 key 分散过期，减少缓存雪崩风险。

### Q9：Chat 会话为什么要迁移到 MySQL？

之前普通聊天记录依赖 JSON 文件，适合开发阶段，但不适合服务化部署。

迁移到 MySQL 后有几个好处：

- 容器重启后数据更稳定。
- 可以支持后续会话列表、分页查询、用户隔离。
- 方便排查历史消息和做审计。
- Redis 只缓存 recent、summary、state，不承担持久化职责。

### Q10：Redisson 在项目里做什么？

Redisson 用来做会话级分布式锁。

当同一个 `sessionId` 同时发起多个 `/api/chat/send` 请求时，只有一个请求可以进入生成流程，其他请求会提示稍后再试。

这样可以避免同一会话消息顺序错乱。

### Q11：为什么缓存 key 要加 `env`？

因为同一套 Redis 可能被开发、测试、预发环境共用。如果 key 不区分环境，容易互相污染。

所以 key 前缀统一是：

```text
agent:{env}:...
```

默认是 `dev`，也可以通过配置改成 `test`、`prod`。

### Q12：Redis 缓存里为什么要限制 value 大小？

RAG 检索结果、最近消息、长期记忆结果都可能变大。如果不限制 value 大小，Redis 内存会被少数大 key 占用。

所以配置了 `agent.redis.max-value-bytes`。超过大小就不写缓存，让请求走主链路。

### Q13：这个 Redis 改造有没有大规模重构？

没有。

我优先复用现有结构：

- Chat 仍然在原有 Controller/Service 链路上补缓存和 MySQL 存储。
- RAG 仍然复用原有 KnowledgeBase、EmbeddingModel、retrieve 流程。
- 长期记忆仍然复用现有 MyBatis、Milvus、BGE 逻辑。

新增的是 Redis 配置、key 工具、缓存包装和少量 Mapper。

### Q14：怎么验证 Redis 真的生效？

可以从三个层面验证：

第一，看 Redis key：

```bash
docker compose -f docker/docker-compose.yml exec redis redis-cli KEYS "agent:dev:*"
```

第二，看 TTL：

```bash
docker compose -f docker/docker-compose.yml exec redis redis-cli TTL <key>
```

第三，看业务行为：

- 连续调用相同 RAG retrieve，第二次应该命中缓存。
- 新增/删除文档后 `kbVersion` 应递增。
- 新增/删除记忆后 `memoryVersion` 应递增。
- Chat 发送消息后应出现 recent、summary、state key。

### Q15：项目后续还能怎么优化？

后续可以继续做：

- 增加缓存命中率统计。
- 加 Redis 慢查询和 key 空间监控。
- 对 RAG retrieve cache 增加更细的参数版本。
- 引入 Caffeine 做本地一级缓存，Redis 做二级缓存。
- 第四阶段实现任务状态缓存和接口限流。
- 把配置迁移到 Nacos，实现动态调整 TTL。
