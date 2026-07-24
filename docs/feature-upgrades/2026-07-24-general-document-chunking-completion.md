# 通用结构感知父子切片升级完成报告

## 1. 功能概述

本次升级将 RAG 文档导入从简历特化的纯文本切片，升级为：

`格式适配器 → ParsedDocument 统一文档树 → PARENT/CHILD 切片 → 异步批量向量化 → generation 原子发布`

实现范围包括 PDF、DOCX、Markdown、TXT 的结构解析，父子切片，MinIO 原文件保存，MySQL 任务与 generation 状态，Redis Streams 调度，BGE/Milvus 批处理，active generation 检索隔离，以及前端任务进度展示。问答侧已有的确定性简历抽取保持不变。

## 2. 升级完成条目清单

- [x] 新增 `ParsedDocument`、`SourceSpan` 和 `HEADING/PARAGRAPH/LIST_ITEM/TABLE/CODE` 统一块模型。
- [x] PDF 使用页、坐标、字号、粗体和间距识别标题、段落与简单表格。
- [x] DOCX 读取 Heading 样式、outline level、编号、段落和表格。
- [x] Markdown 使用 CommonMark/GFM Tables 0.28.0 AST；TXT 使用空行、编号、列表和短标题启发式。
- [x] 删除切片器中的简历标题、标签和日期范围特判。
- [x] 实现 PARENT 1000/1400 与 CHILD 96/320/448、overlap 48 的结构感知切片。
- [x] embedding 文本包含文档名、标题路径和原文，正文存储保持原文；先做保守估算切分，再调用 TEI `/tokenize` 精确校验，确保最终输入不超过 BGE 512 token。
- [x] 保存父块关系、标题路径、页码/block 范围、稳定来源锚点和 parser/chunker 版本。
- [x] 新增默认关闭、失败自动回退的 `SemanticBoundaryRefiner`。
- [x] 使用 MinIO `rag-documents` bucket 流式保存原文件和 SHA-256。
- [x] 实现 MySQL job 事实来源、Redis Stream jobId 通知、恢复补发、pending reclaim、心跳接管和分级重试。
- [x] 实现 BGE 最多 32 条/批、Milvus 最多 100 条/批、flush/可见性校验和幂等 chunk/vector ID。
- [x] 实现 generation 事务发布、知识库版本递增、快照原子刷新和旧代补偿清理。
- [x] 使用 `workerId + attempt` 对阶段更新、心跳、暂存、发布、重试和失败写入做租约 fencing，失联旧 worker 不能覆盖接管结果。
- [x] 终态失败和晚到向量写入使用持久化 generation 清理墓碑；单调 `revision` 与条件完成避免旧清理扫描丢失删除过程中的新登记。
- [x] 在文档行锁事务内拒绝并发 reindex；运行中任务禁止删除，删除先提交 MySQL 逻辑状态，再尝试向量清理；失败时由删除墓碑同时补偿 v1/v2，旧 generation 另由 RETIRED 扫描清理。
- [x] 检索缓存键包含 active generation 指纹；BM25 索引按 owner+kb 隔离，快照能清除最后一个已删除的自定义知识库。
- [x] Milvus/BM25 只召回 CHILD，命中后扩展 PARENT 或相邻 CHILD，公开引用保持指向命中 CHILD。
- [x] 两个导入 API 改为 HTTP 202，新增任务查询和文档重建 API。
- [x] 前端增加任务轮询、阶段/状态/版本展示和重建入口。
- [x] Docker Compose 拆分 `api` 与无 Web 端口的 `worker` 角色。
- [x] 增加 v1/v2 双读与 legacy chunk 后台重新向量化；v1 查询只在当前租户 active CHILD ID 集合内分批召回，不自动删除 v1 collection。
- [x] 增加 PDF 页数预检、DOCX 解压大小/条目数预检、流式文本上限、超长标题前缀和单行表格回归，以及覆盖解析/tokenize/embedding/向量写入的墙钟截止时间。
- [x] 在 `AGENTS.md` 固化功能分支与升级完成报告交付规则。

## 3. 解析、切片、异步导入和一致性架构

解析适配器先将不同格式规范化为文档树；确定性切片器按结构块生成不向量化的 PARENT，再按句子、列表项、表格行组或代码行生成 CHILD。表格跨块时重复表头，超长输入继续确定性拆分。

API 接收文件后先写 MinIO，再在 MySQL 创建文档和 `QUEUED` job，随后尝试向 Redis Stream 发布 jobId。Redis 不可用不影响 HTTP 202 接受，worker 会扫描 MySQL 补发。worker 获取任务后按 `PARSING/CHUNKING/EMBEDDING/VECTOR_WRITING/PUBLISHING` 更新阶段，30 秒心跳，2 分钟失联后允许接管；瞬时错误按 10、60、300 秒重试，确定性解析错误直接失败。

每次导入使用固定 jobId、generationId、逻辑 chunkId 和 generation 专属 vectorId。新 generation 先处于 `BUILDING`，写入 MySQL 暂存块和 Milvus v2 CHILD 向量；flush 后校验可见数量，最后在单个 MySQL 事务中切换 active generation、退休旧代、递增知识库版本并完成任务。所有关键写入都校验 workerId 和 attempt 租约代次，接管后的旧 worker 即使晚到也不能发布、重试或标记失败。终态失败或晚到向量写入会登记 `rag_generation_cleanup_tombstone`；worker 只清理非 ACTIVE 且无运行中 attempt 的 generation，并使用单调 revision 条件完成，避免删除期间的新登记被旧扫描移除。旧代经过宽限期异步删除，失败时保留 `RETIRED` 记录供补偿扫描；文档删除向量失败时保留 `rag_vector_delete_tombstone`，由 worker 对 v1/v2 重试全量清理。

API 节点刷新快照时读取 MySQL active generation，并用 generation 指纹隔离检索缓存；BM25 快照按 owner+kb 构建。Milvus v2 查询使用 owner、kb、active generation 过滤，v1 查询使用当前租户 active CHILD ID 白名单分批过滤；两路候选按分数合并，同 chunkId 优先保留 v2 结果。

## 4. API、数据表、Milvus schema 和配置变化

### API

- `POST /api/rag/documents`：返回 HTTP 202 和 `IngestJobAccepted`。
- `POST /api/rag/documents/upload`：返回 HTTP 202 和 `IngestJobAccepted`。
- `GET /api/rag/ingest-jobs/{jobId}`：查询状态、阶段、重试次数、错误和时间。
- `POST /api/rag/documents/{documentId}/reindex`：基于 MinIO 原文件按当前版本重建。
- 文档列表新增状态、最近任务、版本、active generation 和 `canReindex`。

### MySQL

- `rag_document` 增加 `kb_id/object_key/sha256/status/active_generation_id/version/last_job_id/updated_time`。
- 新增 `rag_document_generation`、`rag_ingest_job`、`rag_kb_version`、`rag_vector_delete_tombstone`、`rag_generation_cleanup_tombstone`；generation 清理墓碑使用单调 `revision` 保护并发补偿。
- `knowledge_chunk` 增加 `logical_chunk_id/generation_id/chunk_level/parent_chunk_id/page_end/block_start/block_end/source_anchor/retrieval_text/parser_version/chunker_version`。
- 启动迁移使用 MySQL named lock 串行执行幂等建表、补列和 legacy 回填；已验证可兼容缺少 owner/visibility 字段的旧数据卷。

### Milvus v2

collection 默认名为 `agent_knowledge_chunks_bge_small_zh_v2`，维度 512。字段包含 generation、owner、kb、document、chunk level、parent chunk、source anchor 等；仅 CHILD 写入向量。旧 v1 collection 保留并在迁移期双读。

### 配置

- 新增 `RAG_ROLE=api|worker|all`。
- 新增 `RAG_INGESTION_MINIO_*`、`RAG_INGESTION_REDIS_*`、`MILVUS_COLLECTION_V2`。
- 新增 `RAG_SEMANTIC_BOUNDARY_ENABLED` 及模型配置，默认关闭。
- TEI 设置 `AUTO_TRUNCATE=false`、`MAX_CLIENT_BATCH_SIZE=32`；worker 使用原生 `/tokenize` 做 512 token 最终校验。
- 上传/解析限制：50MB、2000 万字符、2000 页、20000 个切片、单任务 30 分钟。

## 5. 修改模块及关键文件

- `rag-service`：格式适配器、统一结构模型、父子切片、异步导入、generation 仓储与迁移、Redis/MinIO/Milvus/BGE 集成、检索上下文。
- `frontend`：异步任务轮询、状态/阶段/版本和重建交互。
- `docker/docker-compose.yml`：独立 RAG API/worker、MinIO 与新增配置。
- `docker/bge-service/start-bge-service.sh`：关闭静默截断并限制批大小。
- `docs/general-document-chunking.md`、`docs/api-examples.http`、`docs/schema.sql`、`README.md`：架构、API、schema 和运行说明。
- `AGENTS.md`：后续功能开发交付约定。

## 6. 实际执行的测试命令和结果

### Maven/JDK 17 完整测试

```bash
docker run --rm \
  -v /Users/nickyo/Documents/AI_agent/.worktrees/general-document-chunking:/workspace \
  -w /workspace \
  maven:3.9.9-eclipse-temurin-17 \
  mvn -pl rag-service -am test
```

结果：成功。`common` 13 项、`rag-service` 81 项，共 94 项，0 failure、0 error、0 skipped。覆盖四种格式、父子关系、保守与精确 token 上限、原文保持、DOCX 解压预检、重复消息、Redis 发布失败、worker 接管及租约 fencing、部分及晚到向量写入失败、generation 清理 revision 竞态、ACTIVE 扫描后并发换代、MySQL 发布失败、旧 schema 迁移、v1/v2 删除墓碑补偿、批量写/flush 透传、检索缓存换代、owner+kb 及 legacy v1 隔离、并发重建原子拒绝、运行中删除拒绝、墙钟超时和简历确定性回答回归。

多格式评测集包含 PDF/DOCX/Markdown/TXT 共 8 个问题，实际 `Hit@5=1.0`、`MRR=1.0`；阈值分别为 0.85 和 0.70。现有 21 项 RAG 评测回归全部通过。

### Docker Compose

```bash
AUTH_JWT_SECRET=<local-verification-value> \
docker compose -f docker/docker-compose.yml up -d --build
```

结果：成功。全部镜像构建完成；RAG API 与独立 worker 持续运行，RAG `GET /actuator/health` 返回 `{"status":"UP"}`，BGE health 请求成功，Milvus `/healthz` 返回 `OK`。验证值仅通过当前 shell 注入，未写入仓库或本报告。

首次在旧数据卷启动时复现出旧表缺少 `owner_user_id/visibility` 导致 legacy 回填失败；新增失败测试后修复迁移顺序。修复后在同一旧数据卷自动补齐四个字段并成功启动。

### 真实集成链路

- Markdown 导入返回 HTTP 202，job 从 `QUEUED` 到 `SUCCEEDED`，最终阶段为 `PUBLISHING`。
- 初次样本文档发布得到 2 个 PARENT、2 个 CHILD；最终精确-token 样本文档发布得到 3 个 PARENT、3 个 CHILD。所有 CHILD 均有有效 parent 引用，PARENT 的 `vectorized=false`。
- 最终 3 个 CHILD 均写入 `exactEmbeddingTokens` 元数据，最大实际值为 70；检索返回 3 个命中。Milvus 发布前执行 flush 和当前 generation CHILD 数量校验。
- 同一文档并发发起两次 reindex，实际结果为 1 次 HTTP 202 受理、1 次业务拒绝；受理任务成功后文档为 `READY/version=2`，MySQL 为 1 个 ACTIVE 和 1 个 RETIRED generation。
- 宽限期后补偿扫描删除 RETIRED 元数据，数据库收敛为 1 个 ACTIVE、0 个 RETIRED，当前代仍为 2 个 PARENT、2 个 CHILD。
- 独立故障验证中，Redis 停止时上传仍返回 HTTP 202，MySQL 状态保持 `QUEUED`；Redis 恢复后扫描补发并完成为 `SUCCEEDED`。
- 独立删除故障验证中，Milvus 停止时删除文档先完成 MySQL 逻辑删除并保留 1 条向量删除墓碑；Milvus 恢复且 worker 重启后墓碑收敛为 0，v1/v2 删除补偿完成。
- 最终镜像在旧数据卷上自动为 `rag_generation_cleanup_tombstone` 补齐 `revision BIGINT NOT NULL DEFAULT 1`。实测墓碑从 revision 1 递增为 2 后，用旧 revision 1 条件删除影响 0 行且 revision 2 保留。
- 最终镜像再次完成 HTTP 202 → `SUCCEEDED/PUBLISHING` 实链路，产生 2 个 PARENT、2 个 CHILD，父子引用缺失数为 0，CHILD 最大精确 embedding token 为 58，检索返回 2 个同源命中。
- 对真实 ACTIVE generation 登记清理墓碑后，worker 仅丢弃墓碑：墓碑由 1 收敛为 0，14 个 generation chunk 完整保留，文档仍有 1 个 active generation，证明 ACTIVE 路径不会误删向量对应元数据。

### 其他检查

```bash
node --check frontend/src/app.js
AUTH_JWT_SECRET=<local-verification-value> docker compose -f docker/docker-compose.yml config --quiet
git diff --check
```

结果：全部成功。

## 7. 旧数据迁移与兼容性

- 旧 MySQL chunk 回填为 `legacy-<documentId>` generation，逻辑 chunkId 保持不变。
- 后台按 32/100 批次重新 embedding 到 v2；迁移期查询双读 v1/v2。
- 没有 MinIO `object_key` 的旧文档保持可检索，但 `canReindex=false`，不会伪造原文件。
- 新增表和列均为向后兼容扩展；部署和回滚均不自动删除 v1 collection 或旧数据。
- 两个原有导入 URL 保留，但成功响应从同步结果改为 HTTP 202 job，调用方需按 jobId 轮询。

## 8. 已知风险、限制及回滚方式

- PDF 仅支持可复制文本；扫描件 OCR 未实现，会以确定性解析错误结束任务。
- PDF 表格识别只覆盖规则简单的布局；复杂合并单元格和跨页表格仍有限制。
- 结构切片阶段仍使用词法 token 与 UTF-8 字节数/3 的较大值控制父子目标；向量化前会调用当前 BGE 服务的 TEI `/tokenize` 精确复核并确定性续拆，最终输入硬限制为 512。若 tokenizer 服务不可用，任务按瞬时错误重试，不会绕过校验或静默截断。
- 语义边界增强默认关闭，真实外部模型质量与可用性未纳入本次离线评测；任何错误会回退确定性切片。
- v1/v2 双读期间存储和查询成本会临时增加；v1 不含租户字段，因此按当前租户 active CHILD ID 每 500 个构造过滤批次，旧文档较多时查询开销高于 v2。两套候选按 chunkId 去重。
- 当前 worker 默认并发 1，属于一致性优先的基线；水平扩容吞吐评测未实现。
- 30 分钟墙钟截止时间会中断超时操作并将任务置为失败；晚到的向量写入在返回后会重新校验租约并登记持久化 generation 清理墓碑。若第三方驱动永久忽略 Java interruption，遗留 daemon 调用仍只能随 worker 进程退出而终止，但不能通过 publication fencing 成为 active generation；其返回后登记的 revision 会由后续补偿扫描收敛。

回滚时停止 ingestion worker，部署上一版本，并保留新增 MySQL 表/列、MinIO 原文件及 v1/v2 collection。generation 发布为单事务，未成功发布的新代不会成为 active；旧代仍在宽限期内时可以指回，清理完成后必须从备份恢复或重新索引。任何生产回滚前应先备份 MySQL 和对象存储。

## 9. 分支名和最终提交信息

- 分支：`codex/general-document-chunking`
- 基线：`main` 的 `0c30ab1`
- 最终提交说明：`feat(rag): upgrade general document chunking`
- 报告生成日期：2026-07-24
