package com.example.agentplatform.dao.rag;

import com.example.agentplatform.domain.rag.DocumentProcessingStatus;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.IngestStage;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.LegacyGenerationCandidate;
import com.example.agentplatform.domain.rag.RagDocumentRecord;
import com.example.agentplatform.domain.rag.StoredDocumentObject;
import com.example.agentplatform.service.rag.GenerationCleanupRequest;
import com.example.agentplatform.service.rag.IngestionRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class MysqlIngestionRepository implements IngestionRepository {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final RagIngestionMapper mapper;

    public MysqlIngestionRepository(RagIngestionMapper mapper, RagIngestionSchemaManager schemaManager) {
        this.mapper = mapper;
        schemaManager.initialize();
    }

    @Override
    @Transactional
    public void createDocumentAndJob(RagDocumentRecord document, IngestJobView job) {
        mapper.insertDocument(toRow(document));
        mapper.insertJob(toRow(job));
    }

    @Override
    @Transactional
    public void createReindexJob(String ownerUserId, String documentId, IngestJobView job, Instant now) {
        Map<String, Object> row = mapper.lockDocument(ownerUserId, documentId);
        if (row == null) {
            throw new IllegalArgumentException("文档不存在或无权访问。");
        }
        RagDocumentRecord document = toDocument(row);
        if (!document.lastJobId().isBlank()
                && job(document.lastJobId()).filter(current -> !current.terminal()).isPresent()) {
            throw new IllegalStateException("文档已有导入或重建任务正在处理。");
        }
        mapper.insertJob(toRow(job));
        if (mapper.markDocumentQueued(ownerUserId, documentId, job.jobId(), timestamp(now)) == 0) {
            throw new IllegalStateException("更新文档重建状态失败。");
        }
    }

    @Override
    public Optional<RagDocumentRecord> document(String ownerUserId, String documentId) {
        return Optional.ofNullable(mapper.document(ownerUserId, documentId)).map(this::toDocument);
    }

    @Override
    public List<RagDocumentRecord> documents(String ownerUserId) {
        return mapper.documents(ownerUserId).stream().map(this::toDocument).toList();
    }

    @Override
    public Optional<IngestJobView> job(String ownerUserId, String jobId) {
        return job(jobId).filter(job -> job.ownerUserId().equals(ownerUserId));
    }

    @Override
    public Optional<IngestJobView> job(String jobId) {
        return Optional.ofNullable(mapper.job(jobId)).map(this::toJob);
    }

    @Override
    @Transactional
    public boolean claim(String jobId, String workerId, Instant now) {
        boolean claimed = mapper.claim(jobId, workerId, timestamp(now)) == 1;
        if (claimed) {
            mapper.markDocumentProcessing(jobId, timestamp(now));
        }
        return claimed;
    }

    @Override
    public boolean updateStage(String jobId,
                               String workerId,
                               int attempt,
                               IngestStage stage,
                               Instant now) {
        return mapper.updateStage(jobId, workerId, attempt, stage.name(), timestamp(now)) == 1;
    }

    @Override
    public boolean heartbeat(String jobId, String workerId, int attempt, Instant now) {
        return mapper.heartbeat(jobId, workerId, attempt, timestamp(now)) == 1;
    }

    @Override
    @Transactional
    public boolean stageGeneration(String jobId,
                                   String workerId,
                                   int attempt,
                                   String generationId,
                                   String parserVersion,
                                   String chunkerVersion,
                                   List<KnowledgeChunk> chunks,
                                   Instant now) {
        if (mapper.lockLease(jobId, workerId, attempt) == null) {
            return false;
        }
        IngestJobView job = job(jobId).orElseThrow(() -> new IllegalArgumentException("导入任务不存在。"));
        if (job.status() != IngestJobStatus.RUNNING || !job.generationId().equals(generationId)) {
            throw new IllegalStateException("任务不处于可暂存 generation 的状态。");
        }
        mapper.upsertBuildingGeneration(jobId, parserVersion, chunkerVersion, chunks.size(), timestamp(now));
        mapper.deleteGenerationChunks(generationId);
        if (!chunks.isEmpty()) {
            Timestamp createdAt = timestamp(now);
            List<RagIngestChunkRow> rows = chunks.stream()
                    .map(chunk -> new RagIngestChunkRow(
                            chunk.vectorId(), chunk.id(), chunk.kbId(), chunk.documentId(), chunk.generationId(),
                            chunk.chunkLevel(), chunk.parentChunkId(), chunk.chunkIndex(), chunk.title(),
                            chunk.section(), chunk.page(), chunk.pageEnd(), chunk.blockStart(), chunk.blockEnd(),
                            chunk.sourceAnchor(), chunk.content(), chunk.retrievalText(), writeJson(chunk.metadata()),
                            chunk.vectorId(), chunk.tokenCount(), chunk.source(), writeJson(chunk.tags()),
                            chunk.parserVersion(), chunk.chunkerVersion(), chunk.ownerUserId(), chunk.visibility(),
                            createdAt))
                    .toList();
            mapper.insertGenerationChunks(rows);
        }
        return true;
    }

    @Override
    @Transactional
    public boolean publish(String jobId,
                           String workerId,
                           int attempt,
                           String generationId,
                           int chunkCount,
                           Instant now) {
        if (mapper.lockLease(jobId, workerId, attempt) == null) {
            return false;
        }
        IngestJobView job = job(jobId).orElseThrow(() -> new IllegalArgumentException("导入任务不存在。"));
        if (job.status() != IngestJobStatus.RUNNING || !job.generationId().equals(generationId)) {
            throw new IllegalStateException("任务状态不允许发布 generation。");
        }
        Timestamp publishedAt = timestamp(now);
        mapper.retireActiveGenerations(job.documentId(), generationId, publishedAt);
        if (mapper.activateGeneration(generationId, publishedAt) != 1
                || mapper.activateDocument(jobId, generationId, chunkCount, publishedAt) != 1) {
            throw new IllegalStateException("切换 active generation 失败。");
        }
        mapper.incrementKbVersion(jobId, publishedAt);
        if (mapper.completeJob(jobId, publishedAt) != 1) {
            throw new IllegalStateException("完成导入任务失败。");
        }
        mapper.deleteGenerationCleanupTombstone(generationId);
        return true;
    }

    @Override
    @Transactional
    public boolean scheduleRetry(String jobId,
                                 String workerId,
                                 int attempt,
                                 String errorMessage,
                                 Instant retryAt,
                                 Instant now) {
        if (mapper.scheduleRetry(
                jobId, workerId, attempt, errorMessage, timestamp(retryAt), timestamp(now)) != 1) {
            return false;
        }
        mapper.updateDocumentAfterFailure(jobId, DocumentProcessingStatus.QUEUED.name(), timestamp(now));
        return true;
    }

    @Override
    @Transactional
    public boolean fail(String jobId,
                        String workerId,
                        int attempt,
                        String errorMessage,
                        Instant now) {
        if (mapper.failJob(jobId, workerId, attempt, errorMessage, timestamp(now)) != 1) {
            return false;
        }
        mapper.failGeneration(jobId, errorMessage);
        mapper.upsertGenerationCleanupTombstone(
                jobId, job(jobId).orElseThrow().generationId(), attempt, timestamp(now));
        mapper.updateDocumentAfterFailure(jobId, DocumentProcessingStatus.FAILED.name(), timestamp(now));
        return true;
    }

    @Override
    public List<IngestJobView> queuedJobs(int limit, Instant now) {
        return mapper.queuedJobs(Math.max(1, limit), timestamp(now)).stream().map(this::toJob).toList();
    }

    @Override
    public void reclaimStaleJobs(Instant staleBefore, Instant now) {
        mapper.reclaimStaleJobs(timestamp(staleBefore), timestamp(now));
    }

    @Override
    public List<KnowledgeChunk> activeChunks(String ownerUserId, String kbId) {
        return mapper.activeChunks(ownerUserId, kbId).stream().map(this::toChunk).toList();
    }

    @Override
    public long kbVersion(String ownerUserId, String kbId) {
        Long version = mapper.kbVersion(ownerUserId, kbId);
        return version == null ? 0 : version;
    }

    @Override
    public List<String> retiredGenerations(Instant before, int limit) {
        return mapper.retiredGenerations(timestamp(before), Math.max(1, limit));
    }

    @Override
    @Transactional
    public void deleteRetiredGeneration(String generationId) {
        mapper.deleteRetiredGenerationChunks(generationId);
        mapper.deleteRetiredGeneration(generationId);
    }

    @Override
    public List<String> vectorDeleteTombstones(int limit) {
        return mapper.vectorDeleteTombstones(Math.max(1, limit));
    }

    @Override
    public void completeVectorDeletion(String documentId) {
        mapper.deleteVectorDeleteTombstone(documentId);
    }

    @Override
    public void requestGenerationCleanup(
            String jobId, String generationId, int attempt, Instant now) {
        mapper.upsertGenerationCleanupTombstone(
                jobId, generationId, attempt, timestamp(now));
    }

    @Override
    public List<GenerationCleanupRequest> generationCleanupTombstones(int limit) {
        return cleanupRequests(mapper.generationCleanupTombstones(Math.max(1, limit)));
    }

    @Override
    public List<GenerationCleanupRequest> activeGenerationCleanupTombstones(int limit) {
        return cleanupRequests(mapper.activeGenerationCleanupTombstones(Math.max(1, limit)));
    }

    @Override
    public void discardActiveGenerationCleanup(String generationId, long revision) {
        mapper.discardActiveGenerationCleanupTombstone(generationId, revision);
    }

    @Override
    @Transactional
    public void completeGenerationCleanup(String generationId, long revision) {
        if (mapper.deleteGenerationCleanupTombstoneRevision(generationId, revision) == 0) {
            return;
        }
        mapper.deleteFailedGenerationChunks(generationId);
        mapper.deleteFailedGeneration(generationId);
    }

    @Override
    public List<LegacyGenerationCandidate> legacyGenerationsForMigration(int limit) {
        return mapper.legacyGenerationsForMigration(Math.max(1, limit)).stream()
                .map(row -> new LegacyGenerationCandidate(
                        string(row, "generation_id"), string(row, "document_id"),
                        string(row, "owner_user_id"), string(row, "kb_id")))
                .toList();
    }

    @Override
    public List<KnowledgeChunk> generationChunks(String generationId) {
        return mapper.generationChunks(generationId).stream().map(this::toChunk).toList();
    }

    private List<GenerationCleanupRequest> cleanupRequests(List<Map<String, Object>> rows) {
        return rows.stream()
                .map(row -> new GenerationCleanupRequest(
                        string(row, "generation_id"), longValue(row, "revision")))
                .toList();
    }

    @Override
    public void markLegacyGenerationMigrated(String generationId, Instant now) {
        mapper.markLegacyGenerationMigrated(generationId, timestamp(now));
    }

    @Override
    @Transactional
    public boolean deleteDocument(String ownerUserId, String documentId, String kbId, Instant now) {
        Map<String, Object> row = mapper.lockDocument(ownerUserId, documentId);
        if (row == null) {
            return false;
        }
        RagDocumentRecord document = toDocument(row);
        if (!document.lastJobId().isBlank()
                && job(document.lastJobId()).filter(current -> !current.terminal()).isPresent()) {
            throw new IllegalStateException("文档正在导入或重建，不能删除。");
        }
        mapper.upsertVectorDeleteTombstone(
                ownerUserId, documentId, timestamp(now));
        mapper.deleteDocumentJobs(ownerUserId, documentId);
        mapper.deleteDocumentChunks(ownerUserId, documentId);
        mapper.retireDocumentGenerations(ownerUserId, documentId, timestamp(now));
        if (mapper.deleteOwnedDocument(ownerUserId, documentId) != 1) {
            throw new IllegalStateException("删除文档元数据失败。");
        }
        mapper.incrementOwnedKbVersion(ownerUserId, kbId, timestamp(now));
        return true;
    }

    private RagIngestDocumentRow toRow(RagDocumentRecord document) {
        return new RagIngestDocumentRow(
                document.documentId(), document.kbId(), document.name(), document.contentType(),
                document.ownerUserId(), document.visibility(), document.objectKey(), document.sha256(),
                document.status().name(), document.lastJobId(), timestamp(document.createTime()),
                timestamp(document.updatedAt()));
    }

    private RagIngestJobRow toRow(IngestJobView job) {
        return new RagIngestJobRow(
                job.jobId(), job.documentId(), job.generationId(), job.kbId(), job.ownerUserId(),
                job.status().name(), job.stage() == null ? null : job.stage().name(), job.attempt(),
                job.maxAttempts(), job.workerId(), job.errorMessage(), timestamp(job.retryAt()),
                timestampNullable(job.heartbeatAt()), timestamp(job.createdAt()), timestamp(job.updatedAt()),
                timestampNullable(job.startedAt()), timestampNullable(job.completedAt()));
    }

    private RagDocumentRecord toDocument(Map<String, Object> row) {
        String contentType = string(row, "content_type");
        return new RagDocumentRecord(
                string(row, "document_id"), string(row, "kb_id"), string(row, "name"), contentType,
                new StoredDocumentObject("rag-documents", string(row, "object_key"), string(row, "sha256"), 0,
                        contentType),
                enumValue(DocumentProcessingStatus.class, string(row, "status"), DocumentProcessingStatus.READY),
                string(row, "active_generation_id"), longValue(row, "version"), intValue(row, "chunk_count"),
                string(row, "owner_user_id"), string(row, "visibility"), string(row, "last_job_id"),
                instant(row, "create_time"), instant(row, "updated_time"));
    }

    private IngestJobView toJob(Map<String, Object> row) {
        String stage = string(row, "stage");
        return new IngestJobView(
                string(row, "job_id"), string(row, "document_id"), string(row, "generation_id"),
                string(row, "kb_id"), string(row, "owner_user_id"),
                enumValue(IngestJobStatus.class, string(row, "status"), IngestJobStatus.QUEUED),
                stage.isBlank() ? null : enumValue(IngestStage.class, stage, IngestStage.PARSING),
                intValue(row, "attempt"), intValue(row, "max_attempts"), string(row, "worker_id"),
                string(row, "error_message"), instant(row, "retry_at"), instantNullable(row, "heartbeat_at"),
                instant(row, "created_at"), instant(row, "updated_at"), instantNullable(row, "started_at"),
                instantNullable(row, "completed_at"));
    }

    private KnowledgeChunk toChunk(Map<String, Object> row) {
        return new KnowledgeChunk(
                string(row, "logical_chunk_id"), string(row, "doc_id"), string(row, "kb_id"),
                string(row, "source"), string(row, "title"), string(row, "section"), intValue(row, "page"),
                intValue(row, "chunk_index"), string(row, "content"), readStringList(string(row, "tags")),
                intValue(row, "token_count"), readMap(string(row, "metadata")), string(row, "vector_id"), "",
                0, string(row, "owner_user_id"), string(row, "visibility"), string(row, "generation_id"),
                string(row, "chunk_level"), string(row, "parent_chunk_id"), intValue(row, "page_end"),
                string(row, "source_anchor"), string(row, "retrieval_text"), string(row, "parser_version"),
                string(row, "chunker_version"), intValue(row, "block_start"), intValue(row, "block_end"));
    }

    private String writeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException("序列化切片元数据失败。", exception);
        }
    }

    private List<String> readStringList(String json) {
        if (json.isBlank()) {
            return List.of();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<>() {
            });
        } catch (Exception exception) {
            return List.of();
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json.isBlank()) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<>() {
            });
        } catch (Exception exception) {
            return Map.of();
        }
    }

    private String string(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private int intValue(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.intValue() : parseInt(value);
    }

    private long longValue(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.longValue() : parseLong(value);
    }

    private int parseInt(Object value) {
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private long parseLong(Object value) {
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private Instant instant(Map<String, Object> row, String key) {
        Instant value = instantNullable(row, key);
        return value == null ? Instant.now() : value;
    }

    private Instant instantNullable(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof Date date) {
            return date.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        return null;
    }

    private Timestamp timestamp(Instant instant) {
        return Timestamp.from(instant == null ? Instant.now() : instant);
    }

    private Timestamp timestampNullable(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private <E extends Enum<E>> E enumValue(Class<E> type, String raw, E fallback) {
        try {
            return Enum.valueOf(type, raw);
        } catch (Exception exception) {
            return fallback;
        }
    }
}
