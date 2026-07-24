package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.DocumentProcessingStatus;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.IngestStage;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.LegacyGenerationCandidate;
import com.example.agentplatform.domain.rag.RagDocumentRecord;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class InMemoryIngestionRepository implements IngestionRepository {
    private final Map<String, RagDocumentRecord> documents = new LinkedHashMap<>();
    private final Map<String, IngestJobView> jobs = new LinkedHashMap<>();
    private final Map<String, List<KnowledgeChunk>> generationChunks = new HashMap<>();
    private final Map<String, Long> versions = new HashMap<>();
    private final java.util.LinkedHashSet<String> vectorDeleteTombstones = new java.util.LinkedHashSet<>();
    private final Map<String, GenerationCleanupState> generationCleanupTombstones =
            new LinkedHashMap<>();

    @Override
    public synchronized void createDocumentAndJob(RagDocumentRecord document, IngestJobView job) {
        if (documents.containsKey(document.documentId()) || jobs.containsKey(job.jobId())) {
            throw new IllegalArgumentException("文档或任务已存在。");
        }
        documents.put(document.documentId(), document);
        jobs.put(job.jobId(), job);
    }

    @Override
    public synchronized void createReindexJob(String ownerUserId,
                                              String documentId,
                                              IngestJobView job,
                                              Instant now) {
        RagDocumentRecord document = requireDocument(ownerUserId, documentId);
        if (jobs.containsKey(job.jobId())) {
            return;
        }
        if (!document.lastJobId().isBlank()) {
            IngestJobView current = jobs.get(document.lastJobId());
            if (current != null && !current.terminal()) {
                throw new IllegalStateException("文档已有导入或重建任务正在处理。");
            }
        }
        documents.put(documentId, new RagDocumentRecord(
                document.documentId(), document.kbId(), document.name(), document.contentType(),
                document.storedObject(), DocumentProcessingStatus.QUEUED, document.activeGenerationId(),
                document.version(), document.chunkCount(), document.ownerUserId(), document.visibility(),
                job.jobId(), document.createTime(), now));
        jobs.put(job.jobId(), job);
    }

    @Override
    public synchronized Optional<RagDocumentRecord> document(String ownerUserId, String documentId) {
        RagDocumentRecord document = documents.get(documentId);
        return document != null && document.ownerUserId().equals(ownerUserId)
                ? Optional.of(document)
                : Optional.empty();
    }

    @Override
    public synchronized List<RagDocumentRecord> documents(String ownerUserId) {
        return documents.values().stream()
                .filter(document -> document.ownerUserId().equals(ownerUserId))
                .sorted(Comparator.comparing(RagDocumentRecord::updatedAt).reversed())
                .toList();
    }

    @Override
    public synchronized Optional<IngestJobView> job(String ownerUserId, String jobId) {
        IngestJobView job = jobs.get(jobId);
        return job != null && job.ownerUserId().equals(ownerUserId) ? Optional.of(job) : Optional.empty();
    }

    @Override
    public synchronized Optional<IngestJobView> job(String jobId) {
        return Optional.ofNullable(jobs.get(jobId));
    }

    @Override
    public synchronized boolean claim(String jobId, String workerId, Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (job == null || job.status() != IngestJobStatus.QUEUED || job.retryAt().isAfter(now)) {
            return false;
        }
        IngestJobView running = new IngestJobView(
                job.jobId(), job.documentId(), job.generationId(), job.kbId(), job.ownerUserId(),
                IngestJobStatus.RUNNING, IngestStage.PARSING, job.attempt() + 1, job.maxAttempts(),
                workerId, "", job.retryAt(), now, job.createdAt(), now,
                job.startedAt() == null ? now : job.startedAt(), null);
        jobs.put(jobId, running);
        RagDocumentRecord document = documents.get(job.documentId());
        documents.put(document.documentId(), new RagDocumentRecord(
                document.documentId(), document.kbId(), document.name(), document.contentType(),
                document.storedObject(), DocumentProcessingStatus.PROCESSING, document.activeGenerationId(),
                document.version(), document.chunkCount(), document.ownerUserId(), document.visibility(),
                jobId, document.createTime(), now));
        return true;
    }

    @Override
    public synchronized boolean updateStage(String jobId,
                                            String workerId,
                                            int attempt,
                                            IngestStage stage,
                                            Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (!ownsLease(job, workerId, attempt)) {
            return false;
        }
        jobs.put(jobId, copy(job, job.status(), stage, job.workerId(), job.errorMessage(),
                job.retryAt(), now, job.heartbeatAt(), job.completedAt()));
        return true;
    }

    @Override
    public synchronized boolean heartbeat(String jobId, String workerId, int attempt, Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (!ownsLease(job, workerId, attempt)) {
            return false;
        }
        jobs.put(jobId, copy(job, job.status(), job.stage(), workerId, job.errorMessage(),
                job.retryAt(), now, now, job.completedAt()));
        return true;
    }

    @Override
    public synchronized boolean stageGeneration(String jobId,
                                                String workerId,
                                                int attempt,
                                                String generationId,
                                                String parserVersion,
                                                String chunkerVersion,
                                                List<KnowledgeChunk> chunks,
                                                Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (!ownsLease(job, workerId, attempt) || !job.generationId().equals(generationId)) {
            return false;
        }
        generationChunks.put(generationId, List.copyOf(chunks));
        return true;
    }

    @Override
    public synchronized boolean publish(String jobId,
                                        String workerId,
                                        int attempt,
                                        String generationId,
                                        int chunkCount,
                                        Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (!ownsLease(job, workerId, attempt) || !job.generationId().equals(generationId)
                || !generationChunks.containsKey(generationId)) {
            return false;
        }
        RagDocumentRecord document = documents.get(job.documentId());
        documents.put(document.documentId(), new RagDocumentRecord(
                document.documentId(), document.kbId(), document.name(), document.contentType(),
                document.storedObject(), DocumentProcessingStatus.READY, generationId,
                document.version() + 1, chunkCount, document.ownerUserId(), document.visibility(),
                jobId, document.createTime(), now));
        jobs.put(jobId, copy(job, IngestJobStatus.SUCCEEDED, IngestStage.PUBLISHING, job.workerId(),
                "", job.retryAt(), now, now, now));
        generationCleanupTombstones.remove(generationId);
        versions.merge(versionKey(job.ownerUserId(), job.kbId()), 1L, Long::sum);
        return true;
    }

    @Override
    public synchronized boolean scheduleRetry(String jobId,
                                              String workerId,
                                              int attempt,
                                              String errorMessage,
                                              Instant retryAt,
                                              Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (!ownsLease(job, workerId, attempt)) {
            return false;
        }
        jobs.put(jobId, copy(job, IngestJobStatus.QUEUED, job.stage(), "", errorMessage,
                retryAt, now, null, null));
        RagDocumentRecord document = documents.get(job.documentId());
        documents.put(document.documentId(), new RagDocumentRecord(
                document.documentId(), document.kbId(), document.name(), document.contentType(),
                document.storedObject(),
                document.activeGenerationId().isBlank() ? DocumentProcessingStatus.QUEUED : DocumentProcessingStatus.READY,
                document.activeGenerationId(), document.version(), document.chunkCount(), document.ownerUserId(),
                document.visibility(), jobId, document.createTime(), now));
        return true;
    }

    @Override
    public synchronized boolean fail(String jobId,
                                     String workerId,
                                     int attempt,
                                     String errorMessage,
                                     Instant now) {
        IngestJobView job = jobs.get(jobId);
        if (!ownsLease(job, workerId, attempt)) {
            return false;
        }
        jobs.put(jobId, copy(job, IngestJobStatus.FAILED, job.stage(), job.workerId(), errorMessage,
                job.retryAt(), now, job.heartbeatAt(), now));
        RagDocumentRecord document = documents.get(job.documentId());
        documents.put(document.documentId(), new RagDocumentRecord(
                document.documentId(), document.kbId(), document.name(), document.contentType(),
                document.storedObject(),
                document.activeGenerationId().isBlank() ? DocumentProcessingStatus.FAILED : DocumentProcessingStatus.READY,
                document.activeGenerationId(), document.version(), document.chunkCount(), document.ownerUserId(),
                document.visibility(), jobId, document.createTime(), now));
        requestGenerationCleanup(jobId, job.generationId(), attempt, now);
        return true;
    }

    @Override
    public synchronized List<IngestJobView> queuedJobs(int limit, Instant now) {
        return jobs.values().stream()
                .filter(job -> job.status() == IngestJobStatus.QUEUED && !job.retryAt().isAfter(now))
                .sorted(Comparator.comparing(IngestJobView::createdAt))
                .limit(Math.max(1, limit))
                .toList();
    }

    @Override
    public synchronized void reclaimStaleJobs(Instant staleBefore, Instant now) {
        List<IngestJobView> stale = jobs.values().stream()
                .filter(job -> job.status() == IngestJobStatus.RUNNING)
                .filter(job -> job.heartbeatAt() == null || job.heartbeatAt().isBefore(staleBefore))
                .toList();
        stale.forEach(job -> scheduleRetry(
                job.jobId(), job.workerId(), job.attempt(), "worker heartbeat timeout", now, now));
    }

    @Override
    public synchronized List<KnowledgeChunk> activeChunks(String ownerUserId, String kbId) {
        List<KnowledgeChunk> result = new ArrayList<>();
        documents.values().stream()
                .filter(document -> document.ownerUserId().equals(ownerUserId))
                .filter(document -> document.kbId().equals(kbId))
                .filter(document -> !document.activeGenerationId().isBlank())
                .forEach(document -> result.addAll(
                        generationChunks.getOrDefault(document.activeGenerationId(), List.of())));
        return result;
    }

    @Override
    public synchronized long kbVersion(String ownerUserId, String kbId) {
        return versions.getOrDefault(versionKey(ownerUserId, kbId), 0L);
    }

    @Override
    public synchronized List<String> retiredGenerations(Instant before, int limit) {
        return List.of();
    }

    @Override
    public synchronized void deleteRetiredGeneration(String generationId) {
        generationChunks.remove(generationId);
    }

    @Override
    public synchronized List<String> vectorDeleteTombstones(int limit) {
        return vectorDeleteTombstones.stream().limit(Math.max(1, limit)).toList();
    }

    @Override
    public synchronized void completeVectorDeletion(String documentId) {
        vectorDeleteTombstones.remove(documentId);
    }

    @Override
    public synchronized void requestGenerationCleanup(
            String jobId, String generationId, int attempt, Instant now) {
        generationCleanupTombstones.compute(generationId, (ignored, current) ->
                new GenerationCleanupState(jobId, current == null ? 1 : current.revision() + 1));
    }

    @Override
    public synchronized List<GenerationCleanupRequest> generationCleanupTombstones(int limit) {
        return generationCleanupTombstones.entrySet().stream()
                .filter(entry -> !isActiveGeneration(entry.getKey()))
                .filter(entry -> {
                    IngestJobView job = jobs.get(entry.getValue().jobId());
                    return job == null || job.terminal();
                })
                .map(entry -> new GenerationCleanupRequest(
                        entry.getKey(), entry.getValue().revision()))
                .limit(Math.max(1, limit))
                .toList();
    }

    @Override
    public synchronized List<GenerationCleanupRequest> activeGenerationCleanupTombstones(int limit) {
        return generationCleanupTombstones.entrySet().stream()
                .filter(entry -> isActiveGeneration(entry.getKey()))
                .map(entry -> new GenerationCleanupRequest(
                        entry.getKey(), entry.getValue().revision()))
                .limit(Math.max(1, limit))
                .toList();
    }

    @Override
    public synchronized void discardActiveGenerationCleanup(String generationId, long revision) {
        GenerationCleanupState current = generationCleanupTombstones.get(generationId);
        if (current != null && current.revision() == revision && isActiveGeneration(generationId)) {
            generationCleanupTombstones.remove(generationId);
        }
    }

    @Override
    public synchronized void completeGenerationCleanup(String generationId, long revision) {
        GenerationCleanupState current = generationCleanupTombstones.get(generationId);
        if (current == null || current.revision() != revision) {
            return;
        }
        generationCleanupTombstones.remove(generationId);
        if (!isActiveGeneration(generationId)) {
            generationChunks.remove(generationId);
        }
    }

    @Override
    public synchronized List<LegacyGenerationCandidate> legacyGenerationsForMigration(int limit) {
        return List.of();
    }

    @Override
    public synchronized List<KnowledgeChunk> generationChunks(String generationId) {
        return generationChunks.getOrDefault(generationId, List.of());
    }

    private record GenerationCleanupState(String jobId, long revision) {
    }

    @Override
    public synchronized void markLegacyGenerationMigrated(String generationId, Instant now) {
    }

    @Override
    public synchronized boolean deleteDocument(String ownerUserId, String documentId, String kbId, Instant now) {
        RagDocumentRecord document = documents.get(documentId);
        if (document == null || !document.ownerUserId().equals(ownerUserId)) {
            return false;
        }
        if (!document.lastJobId().isBlank()) {
            IngestJobView current = jobs.get(document.lastJobId());
            if (current != null && !current.terminal()) {
                throw new IllegalStateException("文档正在导入或重建，不能删除。");
            }
        }
        vectorDeleteTombstones.add(documentId);
        documents.remove(documentId);
        jobs.entrySet().removeIf(entry -> entry.getValue().documentId().equals(documentId));
        if (!document.activeGenerationId().isBlank()) {
            generationChunks.remove(document.activeGenerationId());
        }
        versions.merge(versionKey(ownerUserId, kbId), 1L, Long::sum);
        return true;
    }

    private RagDocumentRecord requireDocument(String ownerUserId, String documentId) {
        return document(ownerUserId, documentId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在或无权访问。"));
    }

    private IngestJobView requireJob(String jobId) {
        IngestJobView job = jobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("导入任务不存在。");
        }
        return job;
    }

    private boolean ownsLease(IngestJobView job, String workerId, int attempt) {
        return job != null
                && job.status() == IngestJobStatus.RUNNING
                && job.attempt() == attempt
                && job.workerId().equals(workerId);
    }

    private boolean isActiveGeneration(String generationId) {
        return documents.values().stream()
                .anyMatch(document -> generationId.equals(document.activeGenerationId()));
    }

    private IngestJobView copy(IngestJobView job,
                               IngestJobStatus status,
                               IngestStage stage,
                               String workerId,
                               String error,
                               Instant retryAt,
                               Instant updatedAt,
                               Instant heartbeatAt,
                               Instant completedAt) {
        return new IngestJobView(
                job.jobId(), job.documentId(), job.generationId(), job.kbId(), job.ownerUserId(),
                status, stage, job.attempt(), job.maxAttempts(), workerId, error, retryAt, heartbeatAt,
                job.createdAt(), updatedAt, job.startedAt(), completedAt);
    }

    private String versionKey(String ownerUserId, String kbId) {
        return ownerUserId + ":" + kbId;
    }
}
