package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.util.rag.vector.VectorStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class DocumentIngestionWorker {
    private static final Duration STALE_AFTER = Duration.ofMinutes(2);
    private static final Duration RETIRED_GENERATION_GRACE = Duration.ofMinutes(1);

    private final IngestionRepository repository;
    private final IngestJobQueue queue;
    private final IngestJobHandler processor;
    private final VectorStore vectorStore;
    private final Clock clock;
    private final String workerId;
    private final AtomicBoolean consuming = new AtomicBoolean();

    public DocumentIngestionWorker(IngestionRepository repository,
                                   IngestJobQueue queue,
                                   IngestJobHandler processor,
                                   VectorStore vectorStore,
                                   Clock clock,
                                   String workerId) {
        this.repository = repository;
        this.queue = queue;
        this.processor = processor;
        this.vectorStore = vectorStore;
        this.clock = clock;
        this.workerId = workerId;
    }

    public void consumeOnce() {
        if (!consuming.compareAndSet(false, true)) {
            return;
        }
        try {
            Map<String, IngestQueueMessage> messages = new LinkedHashMap<>();
            queue.claimPending(workerId, 10, STALE_AFTER)
                    .forEach(message -> messages.put(message.recordId(), message));
            queue.read(workerId, 10, Duration.ofMillis(500))
                    .forEach(message -> messages.put(message.recordId(), message));
            for (IngestQueueMessage message : messages.values()) {
                boolean acknowledge = processor.process(message.jobId(), workerId);
                if (acknowledge) {
                    queue.acknowledge(message.recordId());
                }
            }
        } finally {
            consuming.set(false);
        }
    }

    public void recoverQueuedJobs() {
        Instant now = clock.instant();
        repository.reclaimStaleJobs(now.minus(STALE_AFTER), now);
        List<IngestJobView> queued = repository.queuedJobs(100, now);
        queued.forEach(job -> queue.publish(job.jobId()));
    }

    public void cleanupRetiredGenerations() {
        for (GenerationCleanupRequest request : repository.activeGenerationCleanupTombstones(50)) {
            repository.discardActiveGenerationCleanup(
                    request.generationId(), request.revision());
        }
        for (GenerationCleanupRequest request : repository.generationCleanupTombstones(50)) {
            try {
                vectorStore.deleteGeneration(request.generationId());
                repository.completeGenerationCleanup(request.generationId(), request.revision());
            } catch (RuntimeException ignored) {
                // Keep the tombstone; only a terminal, non-active generation is eligible here.
            }
        }
        for (String documentId : repository.vectorDeleteTombstones(50)) {
            try {
                vectorStore.deleteByDocumentId(documentId);
                repository.completeVectorDeletion(documentId);
            } catch (RuntimeException ignored) {
                // Keep the tombstone so both v1 and v2 deletion are retried.
            }
        }
        Instant before = clock.instant().minus(RETIRED_GENERATION_GRACE);
        for (String generationId : repository.retiredGenerations(before, 50)) {
            try {
                vectorStore.deleteGeneration(generationId);
                repository.deleteRetiredGeneration(generationId);
            } catch (RuntimeException ignored) {
                // Keep RETIRED metadata so the next compensation scan retries cleanup.
            }
        }
    }
}
