package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.IngestJobAccepted;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.Vector;
import com.example.agentplatform.util.rag.bm25.SimpleReranker;
import com.example.agentplatform.util.rag.storage.InMemoryDocumentObjectStore;
import com.example.agentplatform.util.rag.vector.InMemoryVectorStore;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentIngestionWorkerTest {
    @Test
    void acknowledgesOnlyMessagesCompletedByProcessor() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        RecordingQueue queue = new RecordingQueue();
        queue.messages.add(new IngestQueueMessage("1-0", "job-ok"));
        queue.messages.add(new IngestQueueMessage("2-0", "job-retry"));
        DocumentIngestionWorker worker = new DocumentIngestionWorker(
                repository, queue, (jobId, workerId) -> jobId.equals("job-ok"),
                new InMemoryVectorStore(new SimpleReranker()), Clock.systemUTC(), "worker-1");

        worker.consumeOnce();

        assertEquals(List.of("1-0"), queue.acknowledged);
    }

    @Test
    void republishesMysqlQueuedJobsAndReclaimsStaleWorkerLease() {
        Instant start = Instant.parse("2026-07-24T00:00:00Z");
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objects = new InMemoryDocumentObjectStore();
        RecordingQueue queue = new RecordingQueue();
        DocumentIngestionService service = new DocumentIngestionService(
                repository, objects, jobId -> false, Clock.fixed(start, ZoneOffset.UTC),
                DocumentIngestionLimits.defaults());
        byte[] bytes = "queued".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "queued.txt", "text/plain",
                new ByteArrayInputStream(bytes), bytes.length);
        assertTrue(repository.claim(accepted.jobId(), "dead-worker", start));

        Clock afterLease = Clock.fixed(start.plus(Duration.ofMinutes(3)), ZoneOffset.UTC);
        DocumentIngestionWorker worker = new DocumentIngestionWorker(
                repository, queue, (jobId, workerId) -> true,
                new InMemoryVectorStore(new SimpleReranker()), afterLease, "worker-2");
        worker.recoverQueuedJobs();

        assertEquals(IngestJobStatus.QUEUED, repository.job(accepted.jobId()).orElseThrow().status());
        assertEquals(List.of(accepted.jobId()), queue.published);
    }

    @Test
    void cleanupFailureLeavesRetiredGenerationForCompensationRetry() {
        Instant now = Instant.parse("2026-07-24T00:10:00Z");
        RetiredRepository repository = new RetiredRepository();
        FailingCleanupVectorStore vectors = new FailingCleanupVectorStore();
        DocumentIngestionWorker worker = new DocumentIngestionWorker(
                repository, new RecordingQueue(), (jobId, workerId) -> true,
                vectors, Clock.fixed(now, ZoneOffset.UTC), "worker-1");

        worker.cleanupRetiredGenerations();
        assertFalse(repository.deleted);

        vectors.fail = false;
        worker.cleanupRetiredGenerations();
        assertTrue(repository.deleted);
    }

    @Test
    void staleWorkerLeaseCannotFailJobClaimedByReplacementWorker() {
        Instant start = Instant.parse("2026-07-24T00:00:00Z");
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objects = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = new DocumentIngestionService(
                repository, objects, jobId -> false, Clock.fixed(start, ZoneOffset.UTC),
                DocumentIngestionLimits.defaults());
        byte[] bytes = "lease fencing".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "lease.txt", "text/plain",
                new ByteArrayInputStream(bytes), bytes.length);
        assertTrue(repository.claim(accepted.jobId(), "worker-old", start));
        int oldAttempt = repository.job(accepted.jobId()).orElseThrow().attempt();

        Instant takeover = start.plus(Duration.ofMinutes(3));
        repository.reclaimStaleJobs(takeover.minus(Duration.ofMinutes(2)), takeover);
        assertTrue(repository.claim(accepted.jobId(), "worker-new", takeover));

        assertFalse(repository.fail(
                accepted.jobId(), "worker-old", oldAttempt, "late old-worker failure", takeover));
        assertEquals(IngestJobStatus.RUNNING, repository.job(accepted.jobId()).orElseThrow().status());
        assertEquals("worker-new", repository.job(accepted.jobId()).orElseThrow().workerId());
    }

    @Test
    void oldCleanupRevisionCannotRemoveTombstoneRegisteredDuringVectorDeletion() {
        Instant now = Instant.parse("2026-07-24T00:20:00Z");
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objects = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = new DocumentIngestionService(
                repository, objects, jobId -> false, Clock.fixed(now, ZoneOffset.UTC),
                DocumentIngestionLimits.defaults());
        byte[] bytes = "late cleanup".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "cleanup.txt", "text/plain",
                new ByteArrayInputStream(bytes), bytes.length);
        assertTrue(repository.claim(accepted.jobId(), "worker-failed", now));
        int attempt = repository.job(accepted.jobId()).orElseThrow().attempt();
        assertTrue(repository.fail(
                accepted.jobId(), "worker-failed", attempt, "deterministic failure", now));
        String generationId = repository.job(accepted.jobId()).orElseThrow().generationId();

        RevisingCleanupVectorStore vectors = new RevisingCleanupVectorStore();
        vectors.afterDelete = () -> repository.requestGenerationCleanup(
                accepted.jobId(), generationId, attempt, now.plusSeconds(1));
        DocumentIngestionWorker worker = new DocumentIngestionWorker(
                repository, new RecordingQueue(), (jobId, workerId) -> true,
                vectors, Clock.fixed(now.plusSeconds(2), ZoneOffset.UTC), "worker-cleanup");

        worker.cleanupRetiredGenerations();

        List<GenerationCleanupRequest> requests = repository.generationCleanupTombstones(10);
        assertEquals(1, requests.size());
        assertEquals(generationId, requests.get(0).generationId());
        assertEquals(2, requests.get(0).revision());

        vectors.afterDelete = null;
        worker.cleanupRetiredGenerations();

        assertTrue(repository.generationCleanupTombstones(10).isEmpty());
        assertEquals(2, vectors.deleteAttempts);
    }

    private static final class RecordingQueue implements IngestJobQueue {
        private final List<IngestQueueMessage> messages = new ArrayList<>();
        private final List<String> acknowledged = new ArrayList<>();
        private final List<String> published = new ArrayList<>();

        @Override
        public boolean publish(String jobId) {
            published.add(jobId);
            return true;
        }

        @Override
        public List<IngestQueueMessage> read(String consumerName, int count, Duration block) {
            List<IngestQueueMessage> result = List.copyOf(messages);
            messages.clear();
            return result;
        }

        @Override
        public List<IngestQueueMessage> claimPending(String consumerName, int count, Duration minimumIdleTime) {
            return List.of();
        }

        @Override
        public void acknowledge(String recordId) {
            acknowledged.add(recordId);
        }
    }

    private static final class RetiredRepository extends InMemoryIngestionRepository {
        private boolean deleted;

        @Override
        public synchronized List<String> retiredGenerations(Instant before, int limit) {
            return deleted ? List.of() : List.of("retired-generation");
        }

        @Override
        public synchronized void deleteRetiredGeneration(String generationId) {
            deleted = true;
        }
    }

    private static final class FailingCleanupVectorStore extends InMemoryVectorStore {
        private boolean fail = true;

        private FailingCleanupVectorStore() {
            super(new SimpleReranker());
        }

        @Override
        public void deleteGeneration(String generationId) {
            if (fail) {
                throw new IllegalStateException("temporary Milvus outage");
            }
        }
    }

    private static final class RevisingCleanupVectorStore extends InMemoryVectorStore {
        private Runnable afterDelete;
        private int deleteAttempts;

        private RevisingCleanupVectorStore() {
            super(new SimpleReranker());
        }

        @Override
        public void deleteGeneration(String generationId) {
            deleteAttempts++;
            if (afterDelete != null) {
                afterDelete.run();
            }
            super.deleteGeneration(generationId);
        }
    }
}
