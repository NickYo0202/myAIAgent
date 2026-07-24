package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.IngestJobAccepted;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.StoredDocumentObject;
import com.example.agentplatform.domain.rag.Vector;
import com.example.agentplatform.util.rag.chunk.HierarchicalChunker;
import com.example.agentplatform.util.rag.embedding.EmbeddingModel;
import com.example.agentplatform.util.rag.parser.StructuredDocumentParser;
import com.example.agentplatform.util.rag.storage.InMemoryDocumentObjectStore;
import com.example.agentplatform.util.rag.vector.InMemoryVectorStore;
import com.example.agentplatform.util.rag.vector.VectorStore;
import com.example.agentplatform.util.rag.bm25.SimpleReranker;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentIngestionPipelineTest {
    @Test
    void acceptsJobThenPublishesGenerationInBatchesIdempotently() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        RecordingJobPublisher publisher = new RecordingJobPublisher();
        DocumentIngestionService service = service(repository, objectStore, publisher);
        String body = "# General Guide\n\n## Retrieval\n\n"
                + "A sentence about dense and keyword retrieval. ".repeat(5_000);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);

        assertEquals(IngestJobStatus.QUEUED, accepted.status());
        assertEquals(List.of(accepted.jobId()), publisher.jobIds);
        assertTrue(repository.document("user-a", accepted.documentId()).orElseThrow().sha256().length() == 64);

        CountingEmbeddingModel embeddingModel = new CountingEmbeddingModel();
        CountingVectorStore vectorStore = new CountingVectorStore();
        DocumentIngestionProcessor processor = processor(repository, objectStore, embeddingModel, vectorStore);

        assertTrue(processor.process(accepted.jobId(), "worker-1"));
        IngestJobView completed = repository.job("user-a", accepted.jobId()).orElseThrow();
        List<KnowledgeChunk> activeChunks = repository.activeChunks("user-a", "default");
        long childCount = activeChunks.stream().filter(chunk -> "CHILD".equals(chunk.chunkLevel())).count();

        assertEquals(IngestJobStatus.SUCCEEDED, completed.status());
        assertTrue(activeChunks.stream().anyMatch(chunk -> "PARENT".equals(chunk.chunkLevel())));
        assertTrue(childCount > 32);
        assertEquals((childCount + 31) / 32, embeddingModel.batchCalls);
        assertEquals((childCount + 99) / 100, vectorStore.batchCalls);
        assertTrue(activeChunks.stream().filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .allMatch(chunk -> !chunk.parentChunkId().isBlank()));
        String generationId = repository.document("user-a", accepted.documentId()).orElseThrow().activeGenerationId();

        assertTrue(processor.process(accepted.jobId(), "worker-1"));
        assertEquals(generationId, repository.document("user-a", accepted.documentId()).orElseThrow().activeGenerationId());
        assertEquals((childCount + 31) / 32, embeddingModel.batchCalls);
    }

    @Test
    void transientVectorFailureKeepsGenerationUnpublishedAndSchedulesRetry() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Guide\n\ncontent for retry".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        VectorStore failing = new CountingVectorStore() {
            @Override
            public void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
                throw new IllegalStateException("temporary vector outage");
            }
        };

        assertFalse(processor(repository, objectStore, new CountingEmbeddingModel(), failing)
                .process(accepted.jobId(), "worker-1"));

        IngestJobView job = repository.job("user-a", accepted.jobId()).orElseThrow();
        assertEquals(IngestJobStatus.QUEUED, job.status());
        assertTrue(job.retryAt().isAfter(job.updatedAt()));
        assertTrue(repository.document("user-a", accepted.documentId()).orElseThrow().activeGenerationId().isBlank());
        assertTrue(repository.activeChunks("user-a", "default").isEmpty());
    }

    @Test
    void deterministicParseFailureDoesNotRetryAndJobsAreOwnerIsolated() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "unsupported".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "archive.zip", "application/zip",
                new ByteArrayInputStream(bytes), bytes.length);

        assertTrue(processor(repository, objectStore, new CountingEmbeddingModel(), new CountingVectorStore())
                .process(accepted.jobId(), "worker-1"));

        assertEquals(IngestJobStatus.FAILED, repository.job("user-a", accepted.jobId()).orElseThrow().status());
        assertTrue(repository.job("user-b", accepted.jobId()).isEmpty());
    }

    @Test
    void reindexReusesStoredObjectButCreatesNewJobAndGeneration() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        RecordingJobPublisher publisher = new RecordingJobPublisher();
        DocumentIngestionService service = service(repository, objectStore, publisher);
        byte[] bytes = "# Guide\n\nreindex content".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted first = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        StoredDocumentObject stored = repository.document("user-a", first.documentId()).orElseThrow().storedObject();
        assertTrue(processor(repository, objectStore, new CountingEmbeddingModel(), new CountingVectorStore())
                .process(first.jobId(), "worker-1"));

        IngestJobAccepted second = service.reindex("user-a", first.documentId());

        assertEquals(first.documentId(), second.documentId());
        assertNotEquals(first.jobId(), second.jobId());
        assertEquals(stored.objectKey(), repository.document("user-a", first.documentId()).orElseThrow().objectKey());
        assertEquals(2, publisher.jobIds.size());
    }

    @Test
    void acceptsQueuedJobWhenRedisPublicationIsTemporarilyUnavailable() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, jobId -> {
            throw new IllegalStateException("redis unavailable");
        });
        byte[] bytes = "# Guide\n\nqueued in mysql".getBytes(StandardCharsets.UTF_8);

        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);

        assertEquals(IngestJobStatus.QUEUED, accepted.status());
        assertEquals(IngestJobStatus.QUEUED, repository.job("user-a", accepted.jobId()).orElseThrow().status());
    }

    @Test
    void mysqlPublicationFailureKeepsPreviousGenerationInactiveAndRetries() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository() {
            @Override
            public synchronized boolean publish(String jobId,
                                                String workerId,
                                                int attempt,
                                                String generationId,
                                                int chunkCount,
                                                java.time.Instant now) {
                throw new IllegalStateException("mysql commit failed");
            }
        };
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Atomic publish\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "atomic.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);

        assertFalse(processor(repository, objectStore, new CountingEmbeddingModel(), new CountingVectorStore())
                .process(accepted.jobId(), "worker-1"));

        assertEquals(IngestJobStatus.QUEUED, repository.job(accepted.jobId()).orElseThrow().status());
        assertTrue(repository.document("user-a", accepted.documentId()).orElseThrow()
                .activeGenerationId().isBlank());
    }

    @Test
    void reindexUsesStableLogicalIdsButGenerationSpecificVectorIds() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Stable\n\nsame source content".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted first = service.accept(
                "user-a", "default", "stable.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        DocumentIngestionProcessor processor = processor(
                repository, objectStore, new CountingEmbeddingModel(), new CountingVectorStore());
        assertTrue(processor.process(first.jobId(), "worker-1"));
        KnowledgeChunk firstChild = repository.activeChunks("user-a", "default").stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel())).findFirst().orElseThrow();

        IngestJobAccepted second = service.reindex("user-a", first.documentId());
        assertTrue(processor.process(second.jobId(), "worker-1"));
        KnowledgeChunk secondChild = repository.activeChunks("user-a", "default").stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel())).findFirst().orElseThrow();

        assertEquals(firstChild.id(), secondChild.id());
        assertNotEquals(firstChild.vectorId(), secondChild.vectorId());
    }

    @Test
    void partialVectorBatchFailureNeverPublishesGeneration() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = ("# Partial batch\n\n"
                + "Each sentence describes a distinct platform capability and retry behavior. ".repeat(2_000))
                .getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "partial.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        CountingVectorStore partiallyFailing = new CountingVectorStore() {
            @Override
            public void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
                if (batchCalls == 1) {
                    batchCalls++;
                    throw new IllegalStateException("second vector batch failed");
                }
                super.writeBatch(chunks, embeddings);
            }
        };
        DocumentIngestionLimits smallBatches = new DocumentIngestionLimits(
                50L * 1024 * 1024, 20_000_000, 2_000, 20_000,
                Duration.ofMinutes(30), 32, 2);
        DocumentIngestionProcessor processor = new DocumentIngestionProcessor(
                repository, objectStore, new StructuredDocumentParser(), new HierarchicalChunker(),
                new CountingEmbeddingModel(), partiallyFailing, PublishedGenerationListener.noop(),
                Clock.systemUTC(), smallBatches);

        assertFalse(processor.process(accepted.jobId(), "worker-1"));

        assertEquals(2, partiallyFailing.batchCalls);
        assertEquals(IngestJobStatus.QUEUED, repository.job(accepted.jobId()).orElseThrow().status());
        assertTrue(repository.document("user-a", accepted.documentId()).orElseThrow()
                .activeGenerationId().isBlank());
        assertTrue(repository.activeChunks("user-a", "default").isEmpty());
    }

    @Test
    void rejectsConcurrentReindexForSameDocument() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Guide\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> service.reindex("user-a", accepted.documentId()));
    }

    @Test
    void repositoryEnforcesSingleActiveReindexInsideAtomicWrite() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Guide\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        java.time.Instant now = java.time.Instant.now();
        IngestJobView competing = new IngestJobView(
                "competing-job", accepted.documentId(), "competing-generation", "default", "user-a",
                IngestJobStatus.QUEUED, null, 0, 4, "", "", now, null,
                now, now, null, null);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> repository.createReindexJob(
                        "user-a", accepted.documentId(), competing, now));
    }

    @Test
    void rejectsDeleteWhileDocumentJobIsNonTerminal() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Guide\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "guide.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> service.delete("user-a", accepted.documentId()));
        assertTrue(repository.document("user-a", accepted.documentId()).isPresent());
    }

    @Test
    void snapshotRefreshRemovesLastDeletedCustomKnowledgeBase() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Custom\n\nonly custom knowledge".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "custom-kb", "custom.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        assertTrue(processor(repository, objectStore, new CountingEmbeddingModel(), new CountingVectorStore())
                .process(accepted.jobId(), "worker-1"));
        KnowledgeBase knowledgeBase = new KnowledgeBase(
                new com.example.agentplatform.util.rag.chunk.Chunker(),
                new com.example.agentplatform.util.rag.embedding.LocalEmbeddingModel(),
                new InMemoryVectorStore(new SimpleReranker()),
                com.example.agentplatform.dao.rag.DocumentCatalog.inMemory(),
                com.example.agentplatform.dao.rag.ChunkCatalog.inMemory(),
                com.example.agentplatform.dao.rag.EvalCatalog.fromEnv(null),
                120, 0, 0.7, 0.3, 0.0,
                new com.example.agentplatform.util.rag.redis.RagRedisCache(
                        emptyRedisProvider(),
                        new com.fasterxml.jackson.databind.ObjectMapper(),
                        new com.example.agentplatform.common.redis.AgentRedisProperties()));
        KnowledgeSnapshotRefresher refresher = new KnowledgeSnapshotRefresher(repository, knowledgeBase);

        refresher.refreshIfChanged("user-a");
        assertEquals(1, knowledgeBase.documents("user-a").size());
        assertFalse(knowledgeBase.allChunks("user-a").isEmpty());

        repository.deleteDocument("user-a", accepted.documentId(), "custom-kb", java.time.Instant.now());
        refresher.refreshIfChanged("user-a");

        assertTrue(knowledgeBase.documents("user-a").isEmpty());
        assertTrue(knowledgeBase.allChunks("user-a").isEmpty());
    }

    @Test
    void hardDeadlineInterruptsAStuckParserOperation() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        byte[] bytes = "# Slow\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "slow.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        StructuredDocumentParser slowParser = new StructuredDocumentParser() {
            @Override
            public com.example.agentplatform.domain.rag.ParsedDocument parse(
                    String documentId, String filename, String contentType, byte[] input) throws java.io.IOException {
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("parser interrupted", exception);
                }
                return super.parse(documentId, filename, contentType, input);
            }
        };
        DocumentIngestionLimits deadline = new DocumentIngestionLimits(
                50L * 1024 * 1024, 20_000_000, 2_000, 20_000,
                Duration.ofMillis(50), 32, 100);
        DocumentIngestionProcessor processor = new DocumentIngestionProcessor(
                repository, objectStore, slowParser, new HierarchicalChunker(),
                new CountingEmbeddingModel(), new CountingVectorStore(),
                PublishedGenerationListener.noop(), Clock.systemUTC(), deadline);
        long startedAt = System.nanoTime();

        assertTrue(processor.process(accepted.jobId(), "worker-1"));

        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        IngestJobView job = repository.job(accepted.jobId()).orElseThrow();
        assertTrue(elapsedMillis < 2_000);
        assertEquals(IngestJobStatus.FAILED, job.status());
        assertTrue(job.errorMessage().contains("30 分钟"));
    }

    @Test
    void exactEmbeddingTokenizerSplitsHeuristicUnderestimatesBeforeVectorWrite() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service = service(repository, objectStore, new RecordingJobPublisher());
        String body = "A".repeat(1_000);
        byte[] bytes = ("# Exact\n\n" + body).getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service.accept(
                "user-a", "default", "exact.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        ExactCharacterEmbeddingModel embedding = new ExactCharacterEmbeddingModel();

        assertTrue(processor(repository, objectStore, embedding, new CountingVectorStore())
                .process(accepted.jobId(), "worker-1"));

        List<KnowledgeChunk> children = repository.activeChunks("user-a", "default").stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .toList();
        assertTrue(children.size() > 1);
        assertTrue(children.stream().allMatch(chunk -> chunk.retrievalText().length() + 2 <= 512));
        assertTrue(children.stream().allMatch(chunk -> body.contains(chunk.content())));
        assertTrue(children.stream().allMatch(chunk ->
                chunk.metadata().containsKey("exactEmbeddingTokens")));
        assertTrue(embedding.batchCalls > 0);
    }

    @Test
    void failedDocumentVectorDeleteKeepsTombstoneUntilFullV1V2RetrySucceeds() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        byte[] bytes = "# Delete\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = service(
                repository, objectStore, new RecordingJobPublisher()).accept(
                "user-a", "default", "delete.md", "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        assertTrue(processor(
                repository, objectStore, new CountingEmbeddingModel(), new CountingVectorStore())
                .process(accepted.jobId(), "worker-1"));
        DeleteRetryVectorStore vectors = new DeleteRetryVectorStore();
        DocumentIngestionService deletingService = new DocumentIngestionService(
                repository, objectStore, new RecordingJobPublisher(), Clock.systemUTC(),
                DocumentIngestionLimits.defaults(), vectors);

        deletingService.delete("user-a", accepted.documentId());

        assertEquals(List.of(accepted.documentId()), repository.vectorDeleteTombstones(10));
        DocumentIngestionWorker worker = new DocumentIngestionWorker(
                repository, new NoopJobQueue(), (jobId, workerId) -> true,
                vectors, Clock.systemUTC(), "worker-cleanup");
        worker.cleanupRetiredGenerations();
        assertEquals(List.of(accepted.documentId()), repository.vectorDeleteTombstones(10));

        vectors.fail = false;
        worker.cleanupRetiredGenerations();

        assertTrue(repository.vectorDeleteTombstones(10).isEmpty());
        assertEquals(3, vectors.deleteAttempts);
    }

    @Test
    void lateVectorWriteAfterHardDeadlineRequeuesPersistentGenerationCleanup() throws Exception {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        IngestJobAccepted accepted = service(
                repository, objectStore, new RecordingJobPublisher()).accept(
                "user-a", "default", "late-vector.md", "text/markdown",
                new ByteArrayInputStream("# Late\n\ncontent".getBytes(StandardCharsets.UTF_8)), 15);
        LateVectorStore vectors = new LateVectorStore();
        DocumentIngestionLimits deadline = new DocumentIngestionLimits(
                50L * 1024 * 1024, 20_000_000, 2_000, 20_000,
                Duration.ofMillis(200), 32, 100);
        DocumentIngestionProcessor processor = new DocumentIngestionProcessor(
                repository, objectStore, new StructuredDocumentParser(), new HierarchicalChunker(),
                new CountingEmbeddingModel(), vectors, PublishedGenerationListener.noop(),
                Clock.systemUTC(), deadline);

        assertTrue(processor.process(accepted.jobId(), "worker-1"));

        assertEquals(IngestJobStatus.FAILED, repository.job(accepted.jobId()).orElseThrow().status());
        DocumentIngestionWorker cleanupWorker = new DocumentIngestionWorker(
                repository, new NoopJobQueue(), (jobId, workerId) -> true,
                vectors, Clock.systemUTC(), "worker-cleanup");
        cleanupWorker.cleanupRetiredGenerations();
        assertEquals(1, vectors.deletedGenerations);

        assertTrue(vectors.writeCompleted.await(2, TimeUnit.SECONDS));
        assertEquals(List.of(
                        repository.job(accepted.jobId()).orElseThrow().generationId()),
                repository.generationCleanupTombstones(10).stream()
                        .map(GenerationCleanupRequest::generationId)
                        .toList());

        cleanupWorker.cleanupRetiredGenerations();
        assertEquals(2, vectors.deletedGenerations);
        assertTrue(repository.generationCleanupTombstones(10).isEmpty());
        assertTrue(repository.activeChunks("user-a", "default").isEmpty());
    }

    @Test
    void activeGenerationCleanupTombstoneIsDiscardedWithoutDeletingVectors() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        IngestJobAccepted accepted = service(
                repository, objectStore, new RecordingJobPublisher()).accept(
                "user-a", "default", "active.md", "text/markdown",
                new ByteArrayInputStream("# Active\n\ncontent".getBytes(StandardCharsets.UTF_8)), 17);
        CountingVectorStore vectors = new CountingVectorStore();
        assertTrue(processor(
                repository, objectStore, new CountingEmbeddingModel(), vectors)
                .process(accepted.jobId(), "worker-1"));
        IngestJobView succeeded = repository.job(accepted.jobId()).orElseThrow();
        repository.requestGenerationCleanup(
                accepted.jobId(), succeeded.generationId(), succeeded.attempt(), Instant.now());

        new DocumentIngestionWorker(
                repository, new NoopJobQueue(), (jobId, workerId) -> true,
                vectors, Clock.systemUTC(), "worker-cleanup")
                .cleanupRetiredGenerations();

        assertEquals(0, vectors.deletedGenerations);
        assertTrue(repository.generationCleanupTombstones(10).isEmpty());
        assertFalse(repository.activeChunks("user-a", "default").isEmpty());
    }

    @Test
    void activeCleanupScanRetiredByReindexKeepsTombstoneForVectorCleanup() {
        InMemoryIngestionRepository repository = new InMemoryIngestionRepository();
        InMemoryDocumentObjectStore objectStore = new InMemoryDocumentObjectStore();
        DocumentIngestionService service =
                service(repository, objectStore, new RecordingJobPublisher());
        byte[] source = "# First\n\ncontent".getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted first = service.accept(
                "user-a", "default", "reindex-race.md", "text/markdown",
                new ByteArrayInputStream(source), source.length);
        CountingVectorStore vectors = new CountingVectorStore();
        DocumentIngestionProcessor processor =
                processor(repository, objectStore, new CountingEmbeddingModel(), vectors);
        assertTrue(processor.process(first.jobId(), "worker-1"));
        IngestJobView firstJob = repository.job(first.jobId()).orElseThrow();
        repository.requestGenerationCleanup(
                first.jobId(), firstJob.generationId(), firstJob.attempt(), Instant.now());
        GenerationCleanupRequest scanned =
                repository.activeGenerationCleanupTombstones(10).get(0);

        IngestJobAccepted second = service.reindex("user-a", first.documentId());
        assertTrue(processor.process(second.jobId(), "worker-2"));
        assertFalse(repository.generationChunks(firstJob.generationId()).isEmpty());

        repository.discardActiveGenerationCleanup(
                scanned.generationId(), scanned.revision());

        assertEquals(List.of(firstJob.generationId()),
                repository.generationCleanupTombstones(10).stream()
                        .map(GenerationCleanupRequest::generationId)
                        .toList());

        new DocumentIngestionWorker(
                repository, new NoopJobQueue(), (jobId, workerId) -> true,
                vectors, Clock.systemUTC(), "worker-cleanup")
                .cleanupRetiredGenerations();

        assertEquals(1, vectors.deletedGenerations);
        assertTrue(repository.generationCleanupTombstones(10).isEmpty());
        assertTrue(repository.generationChunks(firstJob.generationId()).isEmpty());
        assertEquals(second.jobId(),
                repository.document("user-a", first.documentId()).orElseThrow().lastJobId());
    }

    private DocumentIngestionService service(InMemoryIngestionRepository repository,
                                             InMemoryDocumentObjectStore objectStore,
                                             IngestJobPublisher publisher) {
        return new DocumentIngestionService(repository, objectStore, publisher, Clock.systemUTC(),
                DocumentIngestionLimits.defaults());
    }

    private DocumentIngestionProcessor processor(InMemoryIngestionRepository repository,
                                                 InMemoryDocumentObjectStore objectStore,
                                                 EmbeddingModel embeddingModel,
                                                 VectorStore vectorStore) {
        return new DocumentIngestionProcessor(
                repository,
                objectStore,
                new StructuredDocumentParser(),
                new HierarchicalChunker(),
                embeddingModel,
                vectorStore,
                PublishedGenerationListener.noop(),
                Clock.systemUTC(),
                DocumentIngestionLimits.defaults()
        );
    }

    private static final class RecordingJobPublisher implements IngestJobPublisher {
        private final List<String> jobIds = new ArrayList<>();

        @Override
        public boolean publish(String jobId) {
            jobIds.add(jobId);
            return true;
        }
    }

    private static final class NoopJobQueue implements IngestJobQueue {
        @Override
        public boolean publish(String jobId) {
            return true;
        }

        @Override
        public List<IngestQueueMessage> read(String consumerName, int count, Duration block) {
            return List.of();
        }

        @Override
        public List<IngestQueueMessage> claimPending(
                String consumerName, int count, Duration minimumIdleTime) {
            return List.of();
        }

        @Override
        public void acknowledge(String recordId) {
        }
    }

    private static final class CountingEmbeddingModel implements EmbeddingModel {
        private int batchCalls;

        @Override
        public Vector embed(String text) {
            return new Vector(new double[]{1, Math.max(1, text.length())});
        }

        @Override
        public List<Vector> embedBatch(List<String> texts) {
            batchCalls++;
            return texts.stream().map(this::embed).toList();
        }

        @Override
        public int dimensions() {
            return 2;
        }
    }

    private static final class ExactCharacterEmbeddingModel implements EmbeddingModel {
        private int batchCalls;

        @Override
        public Vector embed(String text) {
            return new Vector(new double[]{1, text.length()});
        }

        @Override
        public List<Vector> embedBatch(List<String> texts) {
            batchCalls++;
            assertTrue(texts.stream().allMatch(text -> text.length() + 2 <= 512));
            return texts.stream().map(this::embed).toList();
        }

        @Override
        public boolean supportsExactTokenCounts() {
            return true;
        }

        @Override
        public List<Integer> tokenCounts(List<String> texts) {
            return texts.stream().map(text -> text.length() + 2).toList();
        }

        @Override
        public int dimensions() {
            return 2;
        }
    }

    private static class CountingVectorStore extends InMemoryVectorStore {
        protected int batchCalls;
        protected int deletedGenerations;

        private CountingVectorStore() {
            super(new SimpleReranker());
        }

        @Override
        public void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
            batchCalls++;
            for (int index = 0; index < chunks.size(); index++) {
                add(chunks.get(index), embeddings.get(index));
            }
        }

        @Override
        public void deleteGeneration(String generationId) {
            deletedGenerations++;
            super.deleteGeneration(generationId);
        }
    }

    private static final class DeleteRetryVectorStore extends InMemoryVectorStore {
        private boolean fail = true;
        private int deleteAttempts;

        private DeleteRetryVectorStore() {
            super(new SimpleReranker());
        }

        @Override
        public void deleteByDocumentId(String documentId) {
            deleteAttempts++;
            if (fail) {
                throw new IllegalStateException("temporary v1/v2 delete failure");
            }
            super.deleteByDocumentId(documentId);
        }
    }

    private static final class LateVectorStore extends InMemoryVectorStore {
        private final CountDownLatch writeCompleted = new CountDownLatch(1);
        private volatile int deletedGenerations;

        private LateVectorStore() {
            super(new SimpleReranker());
        }

        @Override
        public void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
            long finishAt = System.nanoTime() + Duration.ofMillis(500).toNanos();
            while (System.nanoTime() < finishAt) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    // Simulate an external driver that ignores Java interruption.
                }
            }
            super.writeBatch(chunks, embeddings);
            writeCompleted.countDown();
        }

        @Override
        public void deleteGeneration(String generationId) {
            deletedGenerations++;
            super.deleteGeneration(generationId);
        }
    }

    private static org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate>
    emptyRedisProvider() {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public org.springframework.data.redis.core.StringRedisTemplate getObject(Object... args) {
                return null;
            }

            @Override
            public org.springframework.data.redis.core.StringRedisTemplate getIfAvailable() {
                return null;
            }

            @Override
            public org.springframework.data.redis.core.StringRedisTemplate getIfUnique() {
                return null;
            }

            @Override
            public org.springframework.data.redis.core.StringRedisTemplate getObject() {
                return null;
            }

            @Override
            public java.util.Iterator<org.springframework.data.redis.core.StringRedisTemplate> iterator() {
                return java.util.Collections.emptyIterator();
            }
        };
    }
}
