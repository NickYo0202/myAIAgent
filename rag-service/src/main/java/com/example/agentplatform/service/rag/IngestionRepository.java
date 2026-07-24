package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.IngestStage;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.LegacyGenerationCandidate;
import com.example.agentplatform.domain.rag.RagDocumentRecord;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface IngestionRepository {
    void createDocumentAndJob(RagDocumentRecord document, IngestJobView job);

    void createReindexJob(String ownerUserId, String documentId, IngestJobView job, Instant now);

    Optional<RagDocumentRecord> document(String ownerUserId, String documentId);

    List<RagDocumentRecord> documents(String ownerUserId);

    Optional<IngestJobView> job(String ownerUserId, String jobId);

    Optional<IngestJobView> job(String jobId);

    boolean claim(String jobId, String workerId, Instant now);

    boolean updateStage(String jobId, String workerId, int attempt, IngestStage stage, Instant now);

    boolean heartbeat(String jobId, String workerId, int attempt, Instant now);

    boolean stageGeneration(String jobId,
                            String workerId,
                            int attempt,
                            String generationId,
                            String parserVersion,
                            String chunkerVersion,
                            List<KnowledgeChunk> chunks,
                            Instant now);

    boolean publish(String jobId,
                    String workerId,
                    int attempt,
                    String generationId,
                    int chunkCount,
                    Instant now);

    boolean scheduleRetry(String jobId,
                          String workerId,
                          int attempt,
                          String errorMessage,
                          Instant retryAt,
                          Instant now);

    boolean fail(String jobId,
                 String workerId,
                 int attempt,
                 String errorMessage,
                 Instant now);

    List<IngestJobView> queuedJobs(int limit, Instant now);

    void reclaimStaleJobs(Instant staleBefore, Instant now);

    List<KnowledgeChunk> activeChunks(String ownerUserId, String kbId);

    long kbVersion(String ownerUserId, String kbId);

    List<String> retiredGenerations(Instant before, int limit);

    void deleteRetiredGeneration(String generationId);

    List<String> vectorDeleteTombstones(int limit);

    void completeVectorDeletion(String documentId);

    void requestGenerationCleanup(String jobId, String generationId, int attempt, Instant now);

    List<GenerationCleanupRequest> generationCleanupTombstones(int limit);

    List<GenerationCleanupRequest> activeGenerationCleanupTombstones(int limit);

    void discardActiveGenerationCleanup(String generationId, long revision);

    void completeGenerationCleanup(String generationId, long revision);

    List<LegacyGenerationCandidate> legacyGenerationsForMigration(int limit);

    List<KnowledgeChunk> generationChunks(String generationId);

    void markLegacyGenerationMigrated(String generationId, Instant now);

    boolean deleteDocument(String ownerUserId, String documentId, String kbId, Instant now);
}
