# 企业级 AI Agent 平台

## 产品与技术设计文档（PRD + Technical Design）

---

# 1. 项目概述

## 1.1 项目名称

企业级 AI Agent 知识库与工作流平台

---

## 1.2 项目背景

随着大模型能力的发展，企业逐渐开始构建私有化 AI 平台，用于企业知识库问答、业务自动化、智能客服、文档处理、AI 绘图等场景。

目前市面上的 Dify、Coze 等平台虽然降低了 AI 应用开发门槛，但在以下方面存在限制：

- 企业私有化能力有限
- 工作流扩展能力受限
- Tool Calling 不灵活
- 与业务系统耦合困难
- 多模型调度能力弱
- 无法深度定制 Agent 能力

因此，需要自研一套企业级 AI Agent 平台，实现：

- 私有化部署
- 企业知识库
- Agent 工作流
- Tool Calling
- 多模型管理
- 文生图能力
- 多轮记忆
- 高可用与可扩展架构

---

# 2. 产品目标

## 2.1 核心目标

构建一套支持：

- AI 对话
- RAG 知识库
- Agent 工作流
- Tool Calling
- 文生图
- 多模型切换
- 私有化部署

的企业级 AI 平台。

---

## 2.2 用户角色

### 管理员

负责：

- 模型管理
- 知识库管理
- 工作流管理
- 用户权限管理

### 普通用户

负责：

- AI 对话
- 上传文档
- 调用 Agent
- 使用工作流

---

# 3. 功能模块设计

---

# 3.1 AI 对话模块

## 功能说明

支持类似 ChatGPT 的 AI 聊天。

支持：

- 流式输出
- 多轮对话
- 会话记忆
- 上下文管理
- Markdown 渲染
- 代码高亮

---

## 功能流程

```text
用户输入
   ↓
Prompt 构建
   ↓
上下文拼接
   ↓
调用 LLM
   ↓
SSE 流式返回
```

---

## 技术方案

### 后端

- Spring Boot
- Spring WebFlux
- SSE

### 模型层

- Ollama
- DeepSeek
- Qwen

---

## 接口设计

### 创建会话

```http
POST /api/chat/session
```

### 发送消息

```http
POST /api/chat/send
```

### SSE 流式响应

```http
GET /api/chat/stream
```

---

# 3.2 RAG 知识库模块

## 功能说明

支持企业知识库上传与智能问答。

支持文件：

- PDF
- DOCX
- TXT
- Markdown

---

## 核心流程

```text
上传文档
   ↓
文本解析
   ↓
Chunk 切片
   ↓
Embedding 向量化
   ↓
存储向量数据库
   ↓
语义检索
   ↓
拼接 Prompt
   ↓
LLM 生成回答
```

---

## 技术方案

### 文档解析

Python：

- PyPDF
- Unstructured
- python-docx

---

### Chunk 切片策略

推荐：

- Recursive Splitter
- 512 Token
- 50 Token Overlap

---

### Embedding 模型

推荐：

- BGE-M3
- BGE-Large-ZH

---

### 向量数据库

推荐：

- Milvus

备选：

- Qdrant

---

## 检索流程

```text
用户问题
   ↓
Embedding
   ↓
向量检索
   ↓
TopK召回
   ↓
Rerank重排序
   ↓
拼Prompt
   ↓
LLM生成答案
```

---

## 防止幻觉方案

- RAG 检索增强
- 引用来源
- Prompt 限制
- TopK 控制
- Rerank
- System Prompt 约束

---

# 3.3 Agent 模块

## 功能说明

实现具备：

- 推理
- 规划
- 工具调用
- 自动执行

能力的 AI Agent。

---

## Agent 工作流程

```text
用户输入
   ↓
LLM 推理
   ↓
生成 Action
   ↓
调用 Tool
   ↓
获取结果
   ↓
继续推理
   ↓
最终输出
```

---

## 技术方案

### Agent 框架

推荐：

- LangGraph

---

## Agent 类型

### ReAct Agent

支持：

- Thought
- Action
- Observation

---

### Plan & Execute Agent

支持：

- 自动任务拆分
- 多步骤执行

---

## Tool Calling 机制

### Tool 定义

```java
@Data
public class ToolDefinition {
    private String name;
    private String description;
    private String api;
    private String method;
}
```

---

## Tool 示例

支持：

- 查询天气
- 查询数据库
- 发邮件
- 调用库存系统
- 查询订单
- 调用 RPC 服务

---

# 3.4 工作流模块

## 功能说明

支持 AI 工作流编排。

类似：

- Dify Workflow
- Coze Workflow
- LangGraph

---

## 工作流结构

```text
Start
  ↓
LLM Node
  ↓
Tool Node
  ↓
Condition Node
  ↓
End
```

---

## 工作流类型

支持：

- 顺序执行
- 条件分支
- 并行执行
- 循环节点

---

## 技术方案

### 工作流引擎

基于 DAG 有向无环图实现。

---

## 数据库设计

### workflow

| 字段 | 类型 | 说明 |
|---|---|---|
| id | bigint | 主键 |
| name | varchar | 工作流名称 |
| config | json | 工作流配置 |

---

### workflow_node

| 字段 | 类型 | 说明 |
|---|---|---|
| id | bigint | 主键 |
| workflow_id | bigint | 工作流ID |
| type | varchar | 节点类型 |
| config | json | 节点配置 |

---

### workflow_edge

| 字段 | 类型 | 说明 |
|---|---|---|
| id | bigint | 主键 |
| source | bigint | 起点 |
| target | bigint | 终点 |

---

# 3.5 文生图模块

## 功能说明

支持 AI 文生图。

---

## 技术方案

推荐：

- ComfyUI

---

## 工作流程

```text
用户输入
   ↓
Agent生成Prompt
   ↓
调用ComfyUI API
   ↓
异步生成图片
   ↓
返回图片URL
```

---

## 功能支持

- 文生图
- 图生图
- 高清修复
- 风格化
- 批量生成

---

# 3.6 多模型管理模块

## 功能说明

支持多个模型统一接入与动态切换。

---

## 支持模型

### LLM

- DeepSeek
- Qwen
- Llama3

---

### Embedding

- BGE-M3
- BGE-Large

---

### 文生图

- SDXL
- Flux

---

## 技术方案

### 统一模型接口

```java
public interface LLMService {
    String chat(String prompt);
}
```

---

## 模型路由策略

| 场景 | 模型 |
|---|---|
| 日常聊天 | DeepSeek |
| 推理任务 | Qwen |
| 向量化 | BGE |
| 文生图 | SDXL |

---

# 4. 系统架构设计

## 4.1 整体架构

```text
前端(Vue/React)
       ↓
SpringBoot API Gateway
       ↓
AI Orchestrator
       ↓
Python Agent Service
       ↓
LangGraph
       ↓
Tool Calling
       ↓
Ollama / OpenAI
       ↓
Milvus 向量库
```

---

# 4.2 服务划分

| 服务 | 职责 |
|---|---|
| gateway-service | API网关 |
| auth-service | 用户认证 |
| chat-service | AI对话 |
| rag-service | 知识库 |
| agent-service | Agent执行 |
| workflow-service | 工作流 |
| image-service | 文生图 |
| model-service | 模型管理 |

---

# 5. 技术架构设计

## 5.1 技术栈

| 模块 | 技术 |
|---|---|
| 后端 | Spring Boot |
| AI 服务 | Python FastAPI |
| Agent | LangGraph |
| 向量数据库 | Milvus |
| 缓存 | Redis |
| 消息队列 | RabbitMQ |
| 数据库 | MySQL |
| 对象存储 | MinIO |
| 模型管理 | Ollama |
| 容器化 | Docker |
| 反向代理 | Nginx |

---

# 5.2 AI 服务通信

## Java → Python

采用：

- HTTP
- gRPC

---

## SSE 流式返回

采用：

- text/event-stream

---

# 5.3 Redis 设计

## 使用场景

### 会话缓存

```text
chat:session:{id}
```

---

### Prompt缓存

```text
prompt:cache:{hash}
```

---

### 用户限流

```text
rate_limit:{userId}
```

---

# 5.4 MQ 设计

## 使用场景

### 文档解析异步化

```text
上传文档
   ↓
发送MQ
   ↓
异步Embedding
```

---

### 图片生成异步化

```text
生成图片
   ↓
发送MQ
   ↓
异步执行ComfyUI
```

---

# 6. 数据库设计

## 6.1 用户表

```sql
CREATE TABLE user (
  id BIGINT PRIMARY KEY,
  username VARCHAR(64),
  password VARCHAR(128),
  create_time DATETIME
);
```

---

## 6.2 会话表

```sql
CREATE TABLE chat_session (
  id BIGINT PRIMARY KEY,
  user_id BIGINT,
  title VARCHAR(255),
  create_time DATETIME
);
```

---

## 6.3 消息表

```sql
CREATE TABLE chat_message (
  id BIGINT PRIMARY KEY,
  session_id BIGINT,
  role VARCHAR(32),
  content TEXT,
  create_time DATETIME
);
```

---

# 7. Docker 部署设计

## 7.1 Docker Compose

服务：

- MySQL
- Redis
- Milvus
- Ollama
- SpringBoot
- Python Agent
- Nginx
- MinIO

---

## 7.2 部署架构

```text
Nginx
  ↓
SpringBoot
  ↓
Python Agent
  ↓
Ollama
```

---

# 8. 高可用设计

## 8.1 模型高可用

采用：

- 模型实例池
- 超时重试
- 熔断降级

---

## 8.2 服务高可用

采用：

- Docker
- Nginx负载均衡
- Redis缓存
- MQ削峰

---

# 9. 性能优化

## 9.1 RAG 优化

### 优化点

- Chunk优化
- TopK优化
- Rerank
- 向量缓存

---

## 9.2 Prompt 优化

### Memory 策略

- Sliding Window
- Summary Memory
- Vector Memory

---

## 9.3 并发优化

### 方案

- WebFlux
- 异步MQ
- Redis缓存
- SSE流式返回

---

# 10. 安全设计

## 功能

- JWT认证
- RBAC权限
- API限流
- Prompt注入防御
- 文件上传校验
- 敏感词过滤

---

# 11. 监控与日志

## 技术方案

- Prometheus
- Grafana
- ELK

---

## 监控指标

- QPS
- Token消耗
- 模型耗时
- Agent执行耗时
- Tool调用成功率

---

# 12. 开发计划

## 第一阶段

### 基础聊天

- Ollama
- DeepSeek
- SSE聊天
- 会话管理

周期：1周

---

## 第二阶段

### RAG知识库

- PDF解析
- Embedding
- Milvus
- 检索增强

周期：1周

---

## 第三阶段

### Agent

- Tool Calling
- ReAct
- LangGraph

周期：1周

---

## 第四阶段

### Workflow

- DAG工作流
- 多Agent
- 条件节点

周期：1周

---

# 13. 简历项目包装

## 项目名称

企业级 AI Agent 平台

---

## 技术栈

Spring Boot、LangGraph、Ollama、Milvus、Redis、RabbitMQ、Docker、MinIO、Nginx

---

## 项目亮点

- 基于 LangGraph 实现企业级 Agent 工作流
- 基于 RAG 实现企业知识库问答
- 支持 Tool Calling 与多Agent协作
- 支持多模型动态路由
- 支持私有化部署
- 支持文生图工作流
- 支持 SSE 流式输出

---

# 14. Codex 构建要求

## 项目目录结构

```text
project-root
 ├── gateway-service
 ├── auth-service
 ├── chat-service
 ├── rag-service
 ├── workflow-service
 ├── agent-service
 ├── image-service
 ├── python-agent
 ├── docker
 ├── docs
 └── frontend
```

---

## 开发规范

### Java

- JDK17
- Spring Boot 3.x
- RESTful API
- OpenAPI

---

### Python

- Python 3.11
- FastAPI
- LangGraph
- Pydantic

---

## API规范

统一返回：

```json
{
  "code": 0,
  "message": "success",
  "data": {}
}
```

---

## 日志规范

采用：

- traceId
- requestId
- 链路追踪

---

# 15. 后续扩展

## 可扩展方向

- MCP协议
- 多Agent协作
- AI自动编排
- SQL Agent
- Browser Agent
- Voice Agent
- AI Coding Agent
- 企业微信机器人
- 飞书机器人

---

# 16. 最终目标

构建一个支持：

- 企业知识库
- Agent
- Workflow
- Tool Calling
- 文生图
- 多模型管理
- 私有化部署

的企业级 AI 平台，并具备生产级可扩展能力。

