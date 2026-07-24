package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.DocumentProcessingStatus;
import com.example.agentplatform.domain.rag.DocumentDeleteResult;
import com.example.agentplatform.domain.rag.IngestJobAccepted;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.DocumentSummary;
import com.example.agentplatform.domain.rag.RagDocumentRecord;
import com.example.agentplatform.domain.rag.StoredDocumentObject;
import com.example.agentplatform.util.rag.storage.DocumentObjectStore;
import com.example.agentplatform.util.rag.vector.VectorStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class DocumentIngestionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(DocumentIngestionService.class);
    private final IngestionRepository repository;
    private final DocumentObjectStore objectStore;
    private final IngestJobPublisher publisher;
    private final Clock clock;
    private final DocumentIngestionLimits limits;
    private final VectorStore vectorStore;

    public DocumentIngestionService(IngestionRepository repository,
                                    DocumentObjectStore objectStore,
                                    IngestJobPublisher publisher,
                                    Clock clock,
                                    DocumentIngestionLimits limits) {
        this(repository, objectStore, publisher, clock, limits, null);
    }

    public DocumentIngestionService(IngestionRepository repository,
                                    DocumentObjectStore objectStore,
                                    IngestJobPublisher publisher,
                                    Clock clock,
                                    DocumentIngestionLimits limits,
                                    VectorStore vectorStore) {
        this.repository = repository;
        this.objectStore = objectStore;
        this.publisher = publisher;
        this.clock = clock;
        this.limits = limits;
        this.vectorStore = vectorStore;
    }

    public IngestJobAccepted accept(String ownerUserId,
                                    String kbId,
                                    String filename,
                                    String contentType,
                                    InputStream input,
                                    long size) {
        String owner = required(ownerUserId, "用户 ID");
        String name = normalizeFilename(filename);
        String normalizedKb = blankToDefault(kbId, "default");
        String normalizedType = blankToDefault(contentType, "application/octet-stream");
        if (input == null) {
            throw new IllegalArgumentException("文档内容不能为空。");
        }
        if (size < 0 || size > limits.maxUploadBytes()) {
            throw new IllegalArgumentException("文档大小必须在 0 到 50MB 之间。");
        }
        Instant now = clock.instant();
        String documentId = UUID.randomUUID().toString();
        String jobId = UUID.randomUUID().toString();
        String generationId = UUID.randomUUID().toString();
        String objectKey = objectKey(documentId, name);
        try (InputStream stream = input) {
            StoredDocumentObject storedObject = objectStore.save(objectKey, normalizedType, stream, size);
            RagDocumentRecord document = new RagDocumentRecord(
                    documentId, normalizedKb, name, normalizedType, storedObject,
                    DocumentProcessingStatus.QUEUED, "", 0, 0, owner, "PRIVATE", jobId, now, now);
            IngestJobView job = newJob(jobId, documentId, generationId, normalizedKb, owner, now);
            repository.createDocumentAndJob(document, job);
            publishBestEffort(jobId);
            return new IngestJobAccepted(jobId, documentId, name, IngestJobStatus.QUEUED);
        } catch (IOException exception) {
            throw new IllegalStateException("保存上传文档失败：" + exception.getMessage(), exception);
        }
    }

    public IngestJobAccepted reindex(String ownerUserId, String documentId) {
        String owner = required(ownerUserId, "用户 ID");
        RagDocumentRecord document = repository.document(owner, documentId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在或无权访问。"));
        if (document.objectKey().isBlank() || !objectStore.exists(document.objectKey())) {
            throw new IllegalStateException("旧文档没有原文件，不能使用新策略重切片。");
        }
        if (!document.lastJobId().isBlank()
                && repository.job(owner, document.lastJobId()).filter(job -> !job.terminal()).isPresent()) {
            throw new IllegalStateException("文档已有导入或重建任务正在处理。");
        }
        Instant now = clock.instant();
        String jobId = UUID.randomUUID().toString();
        String generationId = UUID.randomUUID().toString();
        repository.createReindexJob(owner, documentId,
                newJob(jobId, documentId, generationId, document.kbId(), owner, now), now);
        publishBestEffort(jobId);
        return new IngestJobAccepted(jobId, documentId, document.name(), IngestJobStatus.QUEUED);
    }

    public Optional<IngestJobView> job(String ownerUserId, String jobId) {
        return repository.job(required(ownerUserId, "用户 ID"), jobId);
    }

    public List<DocumentSummary> documents(String ownerUserId) {
        String owner = required(ownerUserId, "用户 ID");
        return repository.documents(owner).stream()
                .map(document -> new DocumentSummary(
                        document.documentId(), document.name(), document.contentType(), document.chunkCount(),
                        document.createTime(), document.ownerUserId(), document.visibility(),
                        document.status().name(), document.lastJobId(), document.version(),
                        !document.objectKey().isBlank(), document.activeGenerationId(), document.updatedAt()))
                .toList();
    }

    public DocumentDeleteResult delete(String ownerUserId, String documentId) {
        String owner = required(ownerUserId, "用户 ID");
        RagDocumentRecord document = repository.document(owner, documentId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在或无权访问。"));
        if (!document.lastJobId().isBlank()
                && repository.job(owner, document.lastJobId()).filter(job -> !job.terminal()).isPresent()) {
            throw new IllegalStateException("文档正在导入或重建，不能删除。");
        }
        if (!repository.deleteDocument(owner, documentId, document.kbId(), clock.instant())) {
            throw new IllegalArgumentException("文档不存在或已删除。");
        }
        if (vectorStore != null) {
            try {
                vectorStore.deleteByDocumentId(documentId);
                repository.completeVectorDeletion(documentId);
            } catch (RuntimeException exception) {
                LOGGER.warn("Deferred vector cleanup for deleted RAG document {}", documentId);
                // The document tombstone remains for the worker's v1/v2 compensation scan.
            }
        }
        if (!document.objectKey().isBlank()) {
            try {
                objectStore.delete(document.objectKey());
            } catch (IOException ignored) {
                // The database deletion has completed; object lifecycle cleanup can collect the orphan.
            }
        }
        return new DocumentDeleteResult(documentId, document.name(), document.chunkCount());
    }

    private void publishBestEffort(String jobId) {
        try {
            publisher.publishNonBlocking(jobId);
        } catch (RuntimeException ignored) {
            // MySQL is the source of truth. The recovery publisher scans QUEUED jobs.
        }
    }

    private IngestJobView newJob(String jobId,
                                 String documentId,
                                 String generationId,
                                 String kbId,
                                 String owner,
                                 Instant now) {
        return new IngestJobView(
                jobId, documentId, generationId, kbId, owner, IngestJobStatus.QUEUED,
                null, 0, 4, "", "", now, null, now, now, null, null);
    }

    private String objectKey(String documentId, String filename) {
        String extension = "";
        int dot = filename.lastIndexOf('.');
        if (dot >= 0 && dot < filename.length() - 1) {
            String candidate = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (candidate.matches("[a-z0-9]{1,10}")) {
                extension = "." + candidate;
            }
        }
        return "documents/" + documentId + "/original" + extension;
    }

    private String normalizeFilename(String value) {
        String filename = blankToDefault(value, "upload.txt").replace('\\', '/');
        filename = filename.substring(filename.lastIndexOf('/') + 1).trim();
        if (filename.isBlank() || filename.length() > 255) {
            throw new IllegalArgumentException("文件名不合法。");
        }
        return filename;
    }

    private String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + "不能为空。");
        }
        return value.trim();
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
