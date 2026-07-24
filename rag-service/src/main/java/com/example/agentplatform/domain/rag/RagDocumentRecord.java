package com.example.agentplatform.domain.rag;

import java.time.Instant;

public record RagDocumentRecord(
        String documentId,
        String kbId,
        String name,
        String contentType,
        StoredDocumentObject storedObject,
        DocumentProcessingStatus status,
        String activeGenerationId,
        long version,
        int chunkCount,
        String ownerUserId,
        String visibility,
        String lastJobId,
        Instant createTime,
        Instant updatedAt
) {
    public RagDocumentRecord {
        kbId = kbId == null || kbId.isBlank() ? "default" : kbId;
        storedObject = storedObject == null ? new StoredDocumentObject("", "", "", 0, contentType) : storedObject;
        status = status == null ? DocumentProcessingStatus.QUEUED : status;
        activeGenerationId = activeGenerationId == null ? "" : activeGenerationId;
        ownerUserId = ownerUserId == null || ownerUserId.isBlank() ? "legacy-user" : ownerUserId;
        visibility = visibility == null || visibility.isBlank() ? "PRIVATE" : visibility;
        lastJobId = lastJobId == null ? "" : lastJobId;
        createTime = createTime == null ? Instant.now() : createTime;
        updatedAt = updatedAt == null ? createTime : updatedAt;
    }

    public String objectKey() {
        return storedObject.objectKey();
    }

    public String sha256() {
        return storedObject.sha256();
    }
}
