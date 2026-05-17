# Redis 缓存前三阶段核心能力开发计划

## 目标

本次迭代在 `feature/redis-cache-core` 分支完成 Redis 缓存核心能力，范围限定为前三阶段：

- Chat 会话缓存
- RAG 热点缓存
- 长期记忆检索缓存

Redis 只作为缓存和并发控制组件，不作为事实数据源。持久化数据仍以 MySQL、Milvus 为准。

## 开发范围

### 1. 基础配置

- 在 `chat-service` 和 `rag-service` 中增加 Redis 依赖。
- Redis 连接配置使用 Spring Boot `spring.data.redis.*`。
- 业务 TTL 使用 `agent.redis.*` 配置。
- 所有 TTL 默认值放在 `application.yml`，后续可以迁移到 Nacos 管理。

### 2. 公共 Redis 工具

- 新增 Redis 配置类 `AgentRedisProperties`。
- 新增 Redis key 构建类 `AgentRedisKeys`。
- 新增 TTL 抖动工具 `AgentRedisTtl`。
- key 前缀统一为 `agent:{env}:...`。

### 3. Chat 会话缓存

- 普通聊天会话和消息迁移到 MySQL：
  - `chat_session`
  - `chat_message`
- 历史 `sessions.json` 只作为兼容导入来源。
- Redis 缓存：
  - `chat:session:{sessionId}:recent`
  - `chat:session:{sessionId}:summary`
  - `chat:session:{sessionId}:state`
- `/api/chat/session/{sessionId}/state` 提供会话状态读取。
- `/api/chat/send` 使用 Redisson 会话锁防止同一会话并发生成。

### 4. RAG 热点缓存

- 缓存 embedding 结果：
  - `embedding:{model}:{textHash}`
- 缓存 retrieve 检索结果：
  - `rag:result:{kbId}:{kbVersion}:{queryHash}`
- 不缓存最终回答，避免知识更新后回答陈旧。
- 文档上传和删除成功后递增 `kbVersion`。

### 5. 长期记忆缓存

- 缓存长期记忆检索结果：
  - `memory:search:{userId}:{memoryVersion}:{queryHash}`
- 记忆新增、删除、清空后递增 `memoryVersion`。
- 缓存失败不影响长期记忆主流程。

## 验证方式

### 单元测试

```bash
docker run --rm \
  -v /Users/nickyo/Documents/AI_agent:/workspace \
  -v /Users/nickyo/.m2:/root/.m2 \
  -w /workspace \
  maven:3.9.9-eclipse-temurin-17 \
  mvn -s docker/maven-settings-aliyun.xml -pl chat-service -am test
```

```bash
docker run --rm \
  -v /Users/nickyo/Documents/AI_agent:/workspace \
  -v /Users/nickyo/.m2:/root/.m2 \
  -w /workspace \
  maven:3.9.9-eclipse-temurin-17 \
  mvn -s docker/maven-settings-aliyun.xml -pl rag-service -am test
```

### 打包验证

```bash
docker run --rm \
  -v /Users/nickyo/Documents/AI_agent:/workspace \
  -v /Users/nickyo/.m2:/root/.m2 \
  -w /workspace \
  maven:3.9.9-eclipse-temurin-17 \
  mvn -s docker/maven-settings-aliyun.xml -pl chat-service -am -Dmaven.test.skip=true package
```

```bash
docker run --rm \
  -v /Users/nickyo/Documents/AI_agent:/workspace \
  -v /Users/nickyo/.m2:/root/.m2 \
  -w /workspace \
  maven:3.9.9-eclipse-temurin-17 \
  mvn -s docker/maven-settings-aliyun.xml -pl rag-service -am -Dmaven.test.skip=true package
```

### Docker 验证

```bash
docker compose -f docker/docker-compose.yml up -d --build redis mysql milvus bge-service rag-service chat-service nginx
docker compose -f docker/docker-compose.yml ps
```

### API 验证

- 调用 `/api/chat/send` 后检查 MySQL `chat_session`、`chat_message`。
- 调用 `/api/chat/session/{sessionId}/state` 检查会话状态。
- 连续调用 `/api/rag/retrieve`，确认第二次可以从 Redis 命中。
- 上传或删除文档后检查 `kbVersion` 递增。
- 连续调用 `/api/memory/search`，确认第二次可以从 Redis 命中。
- 新增、删除、清空记忆后检查 `memoryVersion` 递增。
- 使用 `redis-cli TTL <key>` 检查 TTL 是否来自配置。

## 实施约束

- 不实现第四阶段的任务状态、限流、图片任务状态。
- 不引入 Nacos 依赖。
- 不改现有 API 入参结构。
- Redis 异常时主流程 fail-open。
- 所有新增配置都保留环境变量覆盖能力。
