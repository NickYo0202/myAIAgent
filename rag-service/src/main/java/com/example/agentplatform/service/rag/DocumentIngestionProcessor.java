package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.HierarchicalChunk;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.IngestStage;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.RagDocumentRecord;
import com.example.agentplatform.domain.rag.Vector;
import com.example.agentplatform.util.rag.chunk.HierarchicalChunker;
import com.example.agentplatform.util.rag.embedding.EmbeddingModel;
import com.example.agentplatform.util.rag.parser.StructuredDocumentParser;
import com.example.agentplatform.util.rag.storage.DocumentObjectStore;
import com.example.agentplatform.util.rag.vector.VectorStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public class DocumentIngestionProcessor implements IngestJobHandler {
    private static final List<Duration> RETRY_DELAYS = List.of(
            Duration.ofSeconds(10),
            Duration.ofSeconds(60),
            Duration.ofSeconds(300)
    );

    private final IngestionRepository repository;
    private final DocumentObjectStore objectStore;
    private final StructuredDocumentParser parser;
    private final HierarchicalChunker chunker;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;
    private final PublishedGenerationListener generationListener;
    private final Clock clock;
    private final DocumentIngestionLimits limits;

    public DocumentIngestionProcessor(IngestionRepository repository,
                                      DocumentObjectStore objectStore,
                                      StructuredDocumentParser parser,
                                      HierarchicalChunker chunker,
                                      EmbeddingModel embeddingModel,
                                      VectorStore vectorStore,
                                      PublishedGenerationListener generationListener,
                                      Clock clock,
                                      DocumentIngestionLimits limits) {
        this.repository = repository;
        this.objectStore = objectStore;
        this.parser = parser;
        this.chunker = chunker;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.generationListener = generationListener;
        this.clock = clock;
        this.limits = limits;
    }

    /**
     * @return true when the current stream message may be acknowledged; false when a transient
     * failure has been re-queued and must be published again after its retry delay.
     */
    @Override
    public boolean process(String jobId, String workerId) {
        IngestJobView initial = repository.job(jobId).orElse(null);
        if (initial == null || initial.terminal()) {
            return true;
        }
        Instant now = clock.instant();
        if (!repository.claim(jobId, workerId, now)) {
            return true;
        }
        IngestJobView job = repository.job(jobId).orElseThrow();
        int leaseAttempt = job.attempt();
        Deadline deadline = new Deadline(
                now.plus(limits.maxExecutionTime()),
                System.nanoTime() + limits.maxExecutionTime().toNanos());
        AtomicBoolean leaseValid = new AtomicBoolean(true);
        ScheduledExecutorService heartbeatExecutor = startHeartbeat(
                jobId, workerId, leaseAttempt, leaseValid);
        try {
            RagDocumentRecord document = repository.document(job.ownerUserId(), job.documentId())
                    .orElseThrow(() -> new DeterministicIngestionException("导入文档不存在。"));

            requireLease(repository.updateStage(
                    jobId, workerId, leaseAttempt, IngestStage.PARSING, clock.instant()), leaseValid);
            byte[] bytes;
            try (InputStream input = objectStore.open(document.objectKey())) {
                bytes = readBounded(input, limits.maxUploadBytes());
            }
            ParsedDocument parsed;
            try {
                parsed = callBeforeDeadline(deadline, () ->
                        parser.parse(document.documentId(), document.name(), document.contentType(), bytes));
            } catch (IllegalArgumentException exception) {
                throw new DeterministicIngestionException(exception.getMessage(), exception);
            }
            validateParsedDocument(parsed);
            requireLease(leaseValid.get(), leaseValid);
            checkDeadline(deadline);

            requireLease(repository.updateStage(
                    jobId, workerId, leaseAttempt, IngestStage.CHUNKING, clock.instant()), leaseValid);
            List<HierarchicalChunk> hierarchy = callBeforeDeadline(deadline, () -> chunker.split(parsed));
            if (hierarchy.isEmpty()) {
                throw new DeterministicIngestionException("文档没有可索引内容。");
            }
            if (hierarchy.size() > limits.maxChunks()) {
                throw new DeterministicIngestionException("文档切片数超过限制：" + limits.maxChunks());
            }
            List<KnowledgeChunk> chunks = enforceEmbeddingTokenLimit(
                    toKnowledgeChunks(job, hierarchy), deadline);
            if (chunks.size() > limits.maxChunks()) {
                throw new DeterministicIngestionException(
                        "文档切片数超过限制：" + limits.maxChunks());
            }
            requireLease(repository.stageGeneration(
                    jobId, workerId, leaseAttempt, job.generationId(), parsed.parserVersion(),
                    HierarchicalChunker.VERSION, chunks, clock.instant()), leaseValid);
            checkDeadline(deadline);

            List<KnowledgeChunk> children = chunks.stream()
                    .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                    .toList();
            requireLease(repository.updateStage(
                    jobId, workerId, leaseAttempt, IngestStage.EMBEDDING, clock.instant()), leaseValid);
            List<Vector> embeddings = embed(
                    children, jobId, workerId, leaseAttempt, leaseValid, deadline);

            requireLease(repository.updateStage(
                    jobId, workerId, leaseAttempt, IngestStage.VECTOR_WRITING, clock.instant()), leaseValid);
            writeVectors(children, embeddings, jobId, workerId, leaseAttempt, leaseValid, deadline);
            if (!callBeforeDeadline(
                    deadline, () -> vectorStore.flushAndVerify(job.generationId(), children.size()))) {
                throw new IllegalStateException("Milvus flush 或可见性校验失败。");
            }

            requireLease(repository.updateStage(
                    jobId, workerId, leaseAttempt, IngestStage.PUBLISHING, clock.instant()), leaseValid);
            checkDeadline(deadline);
            requireLease(repository.publish(
                    jobId, workerId, leaseAttempt, job.generationId(), children.size(), clock.instant()), leaseValid);
            RagDocumentRecord published = repository.document(job.ownerUserId(), job.documentId()).orElseThrow();
            try {
                generationListener.published(published, chunks);
            } catch (RuntimeException ignored) {
                // Publication is already committed. API nodes refresh from the MySQL KB version.
            }
            return true;
        } catch (LeaseLostIngestionException exception) {
            return true;
        } catch (DeterministicIngestionException exception) {
            repository.fail(
                    jobId, workerId, leaseAttempt, safeMessage(exception), clock.instant());
            return true;
        } catch (Exception exception) {
            IngestJobView failedJob = repository.job(jobId).orElse(job);
            if (failedJob.attempt() < failedJob.maxAttempts()) {
                Duration delay = RETRY_DELAYS.get(Math.min(
                        Math.max(0, failedJob.attempt() - 1), RETRY_DELAYS.size() - 1));
                Instant failedAt = clock.instant();
                return !repository.scheduleRetry(
                        jobId, workerId, leaseAttempt, safeMessage(exception),
                        failedAt.plus(delay), failedAt);
            }
            repository.fail(
                    jobId, workerId, leaseAttempt, safeMessage(exception), clock.instant());
            return true;
        } finally {
            heartbeatExecutor.shutdownNow();
        }
    }

    private ScheduledExecutorService startHeartbeat(String jobId,
                                                    String workerId,
                                                    int attempt,
                                                    AtomicBoolean leaseValid) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rag-ingest-heartbeat-" + jobId);
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleAtFixedRate(() -> {
            try {
                if (!repository.heartbeat(jobId, workerId, attempt, clock.instant())) {
                    leaseValid.set(false);
                }
            } catch (RuntimeException ignored) {
                // The worker's processing path will surface persistence failures at the next state transition.
            }
        }, 30, 30, TimeUnit.SECONDS);
        return executor;
    }

    private List<Vector> embed(List<KnowledgeChunk> children,
                               String jobId,
                               String workerId,
                               int attempt,
                               AtomicBoolean leaseValid,
                               Deadline deadline) {
        List<Vector> result = new ArrayList<>(children.size());
        for (int start = 0; start < children.size(); start += limits.embeddingBatchSize()) {
            requireLease(leaseValid.get(), leaseValid);
            checkDeadline(deadline);
            int end = Math.min(children.size(), start + limits.embeddingBatchSize());
            List<String> texts = children.subList(start, end).stream()
                    .map(KnowledgeChunk::retrievalText)
                    .toList();
            List<Vector> batch = callBeforeDeadline(deadline, () -> embeddingModel.embedBatch(texts));
            if (batch == null || batch.size() != texts.size()) {
                throw new IllegalStateException("Embedding 批次返回数量不一致。");
            }
            result.addAll(batch);
            requireLease(repository.heartbeat(
                    jobId, workerId, attempt, clock.instant()), leaseValid);
        }
        return result;
    }

    private void writeVectors(List<KnowledgeChunk> children,
                              List<Vector> embeddings,
                              String jobId,
                              String workerId,
                              int attempt,
                              AtomicBoolean leaseValid,
                              Deadline deadline) {
        for (int start = 0; start < children.size(); start += limits.vectorBatchSize()) {
            requireLease(leaseValid.get(), leaseValid);
            checkDeadline(deadline);
            int end = Math.min(children.size(), start + limits.vectorBatchSize());
            List<KnowledgeChunk> chunkBatch = children.subList(start, end);
            List<Vector> embeddingBatch = embeddings.subList(start, end);
            boolean batchLeaseValid = callBeforeDeadline(deadline, () -> {
                vectorStore.writeBatch(chunkBatch, embeddingBatch);
                boolean valid = System.nanoTime() < deadline.nanoDeadline()
                        && repository.heartbeat(
                        jobId, workerId, attempt, clock.instant());
                if (!valid && !chunkBatch.isEmpty()) {
                    repository.requestGenerationCleanup(
                            jobId, chunkBatch.get(0).generationId(), attempt, clock.instant());
                }
                return valid;
            });
            requireLease(batchLeaseValid, leaseValid);
        }
    }

    private void requireLease(boolean valid, AtomicBoolean leaseValid) {
        if (!valid) {
            leaseValid.set(false);
            throw new LeaseLostIngestionException();
        }
    }

    private List<KnowledgeChunk> toKnowledgeChunks(IngestJobView job, List<HierarchicalChunk> hierarchy) {
        List<KnowledgeChunk> result = new ArrayList<>(hierarchy.size());
        int childIndex = 0;
        int parentIndex = 0;
        for (HierarchicalChunk chunk : hierarchy) {
            boolean child = chunk.isChild();
            int index = child ? ++childIndex : ++parentIndex;
            String section = chunk.headingPath().isEmpty()
                    ? "正文"
                    : chunk.headingPath().get(chunk.headingPath().size() - 1);
            result.add(new KnowledgeChunk(
                    chunk.id(),
                    job.documentId(),
                    job.kbId(),
                    chunk.title(),
                    chunk.title(),
                    section,
                    chunk.pageStart(),
                    index,
                    chunk.content(),
                    List.of("knowledge"),
                    chunk.tokenCount(),
                    chunk.metadata(),
                    ChunkStorageIds.forGeneration(job.generationId(), chunk.id()),
                    "",
                    0,
                    job.ownerUserId(),
                    "PRIVATE",
                    job.generationId(),
                    chunk.level().name(),
                    chunk.parentChunkId(),
                    chunk.pageEnd(),
                    chunk.sourceAnchor(),
                    chunk.retrievalText(),
                    chunk.parserVersion(),
                    chunk.chunkerVersion(),
                    chunk.blockStart(),
                    chunk.blockEnd()
            ));
        }
        return result;
    }

    private List<KnowledgeChunk> enforceEmbeddingTokenLimit(List<KnowledgeChunk> chunks,
                                                            Deadline deadline) {
        if (!embeddingModel.supportsExactTokenCounts()) {
            return chunks;
        }
        List<KnowledgeChunk> refined = new ArrayList<>();
        List<KnowledgeChunk> children = chunks.stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .toList();
        List<Integer> initialCounts = exactTokenCounts(
                children.stream().map(KnowledgeChunk::retrievalText).toList(), deadline);
        int childOffset = 0;
        for (KnowledgeChunk chunk : chunks) {
            if (!"CHILD".equals(chunk.chunkLevel())) {
                refined.add(chunk);
                continue;
            }
            int exactCount = initialCounts.get(childOffset++);
            if (exactCount <= 512) {
                refined.add(withExactTokenMetadata(chunk, exactCount));
            } else {
                refined.addAll(splitByExactTokenizer(chunk, deadline));
            }
        }
        List<KnowledgeChunk> reindexed = new ArrayList<>(refined.size());
        int childIndex = 0;
        for (KnowledgeChunk chunk : refined) {
            reindexed.add("CHILD".equals(chunk.chunkLevel())
                    ? copyChunk(chunk, chunk.id(), ++childIndex, chunk.content(),
                    chunk.retrievalText(), chunk.sourceAnchor(), chunk.metadata())
                    : chunk);
        }
        List<KnowledgeChunk> finalChildren = reindexed.stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .toList();
        List<Integer> finalCounts = exactTokenCounts(
                finalChildren.stream().map(KnowledgeChunk::retrievalText).toList(), deadline);
        if (finalCounts.stream().anyMatch(count -> count > 512)) {
            throw new DeterministicIngestionException(
                    "BGE tokenizer 校验失败：切片仍超过 512 token。");
        }
        return List.copyOf(reindexed);
    }

    private List<Integer> exactTokenCounts(List<String> texts, Deadline deadline) {
        List<Integer> result = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += 32) {
            int end = Math.min(texts.size(), start + 32);
            List<String> batch = texts.subList(start, end);
            List<Integer> counts = callBeforeDeadline(
                    deadline, () -> embeddingModel.tokenCounts(batch));
            if (counts == null || counts.size() != batch.size()) {
                throw new IllegalStateException("BGE tokenizer 返回数量不一致。");
            }
            result.addAll(counts);
        }
        return result;
    }

    private List<KnowledgeChunk> splitByExactTokenizer(KnowledgeChunk chunk,
                                                       Deadline deadline) {
        String content = chunk.content();
        int contentPosition = chunk.retrievalText().lastIndexOf(content);
        String prefix = contentPosition < 0
                ? ""
                : chunk.retrievalText().substring(0, contentPosition);
        prefix = exactBoundedPrefix(prefix, deadline);
        List<KnowledgeChunk> result = new ArrayList<>();
        int start = 0;
        int sequence = 0;
        while (start < content.length()) {
            int low = start + 1;
            int high = content.length();
            int best = start;
            while (low <= high) {
                int middle = (low + high) >>> 1;
                String candidate = prefix + content.substring(start, middle);
                int count = exactTokenCounts(List.of(candidate), deadline).get(0);
                if (count <= 512) {
                    best = middle;
                    low = middle + 1;
                } else {
                    high = middle - 1;
                }
            }
            if (best == start) {
                throw new DeterministicIngestionException(
                        "BGE tokenizer 无法在 512 token 内生成非空切片。");
            }
            int end = preferredBoundary(content, start, best);
            if (end <= start) {
                end = best;
            }
            String part = content.substring(start, end);
            String retrievalText = prefix + part;
            int exactTokens = exactTokenCounts(List.of(retrievalText), deadline).get(0);
            if (exactTokens > 512) {
                end = best;
                part = content.substring(start, end);
                retrievalText = prefix + part;
                exactTokens = exactTokenCounts(List.of(retrievalText), deadline).get(0);
            }
            String fragmentId = exactFragmentId(chunk.id(), sequence, part);
            Map<String, Object> metadata = new java.util.LinkedHashMap<>(chunk.metadata());
            metadata.put("exactTokenizerSplit", true);
            metadata.put("exactEmbeddingTokens", exactTokens);
            result.add(copyChunk(
                    chunk, fragmentId, chunk.chunkIndex(), part, retrievalText,
                    chunk.sourceAnchor() + ":token-fragment-" + sequence, metadata));
            sequence++;
            start = end;
        }
        return result;
    }

    private String exactBoundedPrefix(String prefix, Deadline deadline) {
        if (prefix.isBlank() || exactTokenCounts(List.of(prefix), deadline).get(0) <= 64) {
            return prefix;
        }
        int low = 0;
        int high = prefix.length();
        int best = 0;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            int count = exactTokenCounts(List.of(prefix.substring(0, middle)), deadline).get(0);
            if (count <= 63) {
                best = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        String bounded = prefix.substring(0, best);
        return bounded.endsWith("\n") ? bounded : bounded + "\n";
    }

    private int preferredBoundary(String content, int start, int maximum) {
        if (maximum >= content.length()) {
            return maximum;
        }
        int boundary = Math.max(
                Math.max(content.lastIndexOf('\n', maximum - 1),
                        content.lastIndexOf(' ', maximum - 1)),
                Math.max(content.lastIndexOf('。', maximum - 1),
                        content.lastIndexOf('.', maximum - 1)));
        return boundary > start + Math.max(8, (maximum - start) / 2)
                ? boundary + 1
                : maximum;
    }

    private KnowledgeChunk withExactTokenMetadata(KnowledgeChunk chunk, int exactTokens) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(chunk.metadata());
        metadata.put("exactEmbeddingTokens", exactTokens);
        return copyChunk(
                chunk, chunk.id(), chunk.chunkIndex(), chunk.content(), chunk.retrievalText(),
                chunk.sourceAnchor(), metadata);
    }

    private KnowledgeChunk copyChunk(KnowledgeChunk chunk,
                                     String id,
                                     int chunkIndex,
                                     String content,
                                     String retrievalText,
                                     String sourceAnchor,
                                     Map<String, Object> metadata) {
        return new KnowledgeChunk(
                id, chunk.documentId(), chunk.kbId(), chunk.source(), chunk.title(), chunk.section(),
                chunk.page(), chunkIndex, content, chunk.tags(), estimatedTokens(content), metadata,
                ChunkStorageIds.forGeneration(chunk.generationId(), id), chunk.sparseVectorId(), chunk.score(),
                chunk.ownerUserId(), chunk.visibility(), chunk.generationId(), chunk.chunkLevel(),
                chunk.parentChunkId(), chunk.pageEnd(), sourceAnchor, retrievalText,
                chunk.parserVersion(), chunk.chunkerVersion(), chunk.blockStart(), chunk.blockEnd());
    }

    private int estimatedTokens(String content) {
        int lexical = com.example.agentplatform.util.rag.bm25.Tokenizer.tokens(content).size();
        int utf8 = (content.getBytes(StandardCharsets.UTF_8).length + 2) / 3;
        return Math.max(1, Math.max(lexical, utf8));
    }

    private String exactFragmentId(String originalId, int sequence, String content) {
        String suffix = UUID.nameUUIDFromBytes(
                (originalId + ":" + sequence + ":" + content).getBytes(StandardCharsets.UTF_8))
                .toString().substring(0, 12);
        String base = originalId.length() > 230 ? originalId.substring(0, 230) : originalId;
        return base + "-t" + sequence + "-" + suffix;
    }

    private void validateParsedDocument(ParsedDocument document) {
        int characters = document.blocks().stream().mapToInt(block -> block.text().length()).sum();
        if (characters > limits.maxExtractedCharacters()) {
            throw new DeterministicIngestionException(
                    "文档解压后文本超过限制：" + limits.maxExtractedCharacters());
        }
        Object pageCount = document.metadata().get("pageCount");
        if (pageCount instanceof Number number && number.intValue() > limits.maxPages()) {
            throw new DeterministicIngestionException("PDF 页数超过限制：" + limits.maxPages());
        }
    }

    private byte[] readBounded(InputStream input, long maximumBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > maximumBytes) {
                throw new DeterministicIngestionException("原始文档超过 50MB 限制。");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private void checkDeadline(Deadline deadline) {
        if (clock.instant().isAfter(deadline.clockDeadline())
                || System.nanoTime() >= deadline.nanoDeadline()) {
            throw new DeterministicIngestionException("单个导入任务超过 30 分钟执行上限。");
        }
    }

    private <T> T callBeforeDeadline(Deadline deadline, Callable<T> operation) {
        checkDeadline(deadline);
        long remainingNanos = deadline.nanoDeadline() - System.nanoTime();
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rag-ingest-bounded-operation");
            thread.setDaemon(true);
            return thread;
        });
        Future<T> future = executor.submit(operation);
        try {
            return future.get(Math.max(1, remainingNanos), TimeUnit.NANOSECONDS);
        } catch (TimeoutException exception) {
            future.cancel(true);
            throw new DeterministicIngestionException(
                    "单个导入任务超过 30 分钟执行上限。", exception);
        } catch (InterruptedException exception) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("文档导入任务被中断。", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof IOException ioException) {
                throw new DeterministicIngestionException(ioException.getMessage(), ioException);
            }
            throw new IllegalStateException(safeMessage(cause), cause);
        } finally {
            executor.shutdownNow();
        }
    }

    private String safeMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank() ? throwable.getClass().getSimpleName() : message;
    }

    private static final class DeterministicIngestionException extends RuntimeException {
        private DeterministicIngestionException(String message) {
            super(message);
        }

        private DeterministicIngestionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class LeaseLostIngestionException extends RuntimeException {
    }

    private record Deadline(Instant clockDeadline, long nanoDeadline) {
    }
}
