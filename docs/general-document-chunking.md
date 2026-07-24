# 通用结构感知父子切片

## 处理链路

```text
HTTP 202 导入
  → MinIO 原文件
  → MySQL QUEUED job
  → Redis Stream(jobId)
  → 格式适配器
  → ParsedDocument 统一文档树
  → PARENT / CHILD
  → BGE 批量 embedding
  → Milvus v2 暂存
  → flush 与可见性校验
  → MySQL generation 原子发布
  → API 节点按知识库版本刷新 BM25/本地快照
```

MySQL 是任务、文档状态和 active generation 的事实来源。Redis Stream 只携带 jobId；发布 Redis 失败、消费者 pending 或 worker 心跳超时都可以从 MySQL 状态恢复。

## 结构解析

所有适配器输出 `ParsedDocument`，正文块统一为 `HEADING`、`PARAGRAPH`、`LIST_ITEM`、`TABLE`、`CODE`，并附带标题路径、页码、块范围和稳定来源锚点。

| 格式 | 结构来源 |
| --- | --- |
| PDF | 页、坐标、字号、粗体、行间距；连续列间隔规则用于识别简单表格 |
| DOCX | Heading 样式、outline level、编号、段落和表格 |
| Markdown | CommonMark 0.28.0 AST 与 GFM Tables 0.28.0 |
| TXT | 空行、通用编号、列表符号和短标题启发式 |

PDF 当前只解析可复制文本。扫描件不会隐式 OCR，而是以确定性解析错误结束任务。

## 父子切片

- PARENT：目标 1000、硬上限 1400 个估算 token；常规内容只在结构块边界切分，单一结构块超过硬上限时按其内部确定性单元继续拆分；不生成向量。
- CHILD：最小 96、目标 320、硬上限 448、overlap 48。短文档和结构尾部允许小于最小值。
- embedding 输入为“文档名 + 标题路径 + 正文”，正文存储保持原文；输入再次校验不超过 BGE 的 512 token 上限。
- 段落按完整句子、列表按 item、表格按行组并重复表头、代码按行切分。
- 每个块保存 `parentChunkId`、页码范围、block 范围、`sourceAnchor`、parser/chunker version。

可选 `SemanticBoundaryRefiner` 默认关闭。仅当可靠标题少于 2 个或存在超过 896 token 的单段时调用；每文档最多 10 次，每次 10 秒。模型只可返回候选 sentence/block ID，任何异常都回退到确定性切片。

## 异步导入与一致性

- 上传上限 50MB；解压后文本最多 2000 万字符、PDF 最多 2000 页、最多 20000 个切片、单任务最多 30 分钟。
- worker 默认单实例串行消费；每 30 秒心跳，失联 2 分钟后允许接管。
- 瞬时失败按 10、60、300 秒重试；格式不支持、空文档、超限等确定性错误直接失败。
- BGE 每批最多 32 条，Milvus 每批最多 100 条。因此 N 个子块最多产生 `ceil(N/32)` 次 embedding 请求和 `ceil(N/100)` 次 Milvus 写入。
- worker 在 embedding 前调用 TEI `/tokenize` 使用 BGE 实际 tokenizer 复核 512 token 上限；超限 CHILD 按原文边界继续确定性拆分。
- 重复消费复用 jobId、generationId、逻辑 chunkId 和 generation 专属 vectorId。
- 只有 v2 向量 flush 且数量可见后，MySQL 才在一个事务中退休旧代、激活新代、切换文档 active generation、递增 KB version 并完成 job。
- 旧代延迟清理；失败时保留 `RETIRED` 记录，由补偿扫描重试。
- 文档删除先写 `rag_vector_delete_tombstone`；v1/v2 任一集合删除失败时保留 tombstone，由 worker 重试完整的 document delete。
- 终态失败和晚到写入使用 `rag_generation_cleanup_tombstone` 请求异步清理；只有确认 generation 非 ACTIVE 且没有 QUEUED/RUNNING attempt 时才删除。每次登记都会递增 `revision`，worker 只能条件完成自己扫描到的 revision，删除期间再次登记的晚到写入会保留到下一轮。旧 worker 失去租约后不会直接删除接管 worker 正在复用的 generation。

## 检索与上下文

Milvus 和 BM25 只召回 active generation 的 CHILD，并同时校验 owner 与 kb。v1 没有 owner 字段，双读时先用当前 MySQL 快照中的 active logical chunkId 分批构造 Milvus filter，避免其他租户候选占满 topK。命中后优先加载 PARENT；单个父块超过 1200 token 时改用命中 CHILD 及其相邻 CHILD。回答总上下文默认不超过 4000 token，排序分数和公开引用仍指向原命中 CHILD。

## 角色与配置

同一个 `rag-service` 镜像支持：

- `RAG_ROLE=api`：提供 HTTP API，不启动消费调度。
- `RAG_ROLE=worker`：无 Web 端口，启动导入、恢复、迁移和清理调度。
- `RAG_ROLE=all`：本地调试时同时启用。

关键配置包括：

- `RAG_INGESTION_MINIO_ENDPOINT`、`RAG_INGESTION_MINIO_ACCESS_KEY`、`RAG_INGESTION_MINIO_SECRET_KEY`、`RAG_INGESTION_MINIO_BUCKET`
- `RAG_INGESTION_REDIS_STREAM`、`RAG_INGESTION_REDIS_GROUP`
- `MILVUS_COLLECTION_V2`
- `RAG_SEMANTIC_BOUNDARY_ENABLED` 及对应 base URL、API key、model

## 旧数据兼容

启动时 MyBatis DDL 在 MySQL named lock 下串行、幂等执行补表、补列和回填。旧 MySQL chunk 被归入 `legacy-<documentId>` generation，并由后台任务按 32/100 的批次重新 embedding 到 v2 collection，逻辑 chunkId 保持不变。迁移期间查询双读 v1/v2，且不会自动删除 v1 collection。

没有 MinIO `object_key` 的旧文档仍可检索，但 `canReindex=false`，不能使用新解析和父子切片策略重建。部署和回滚时均应保留新增 MySQL 列、表和 v1 collection。
