package com.example.agentplatform.domain.rag;

public record StoredDocumentObject(
        String bucket,
        String objectKey,
        String sha256,
        long size,
        String contentType
) {
    public StoredDocumentObject {
        bucket = bucket == null ? "" : bucket;
        objectKey = objectKey == null ? "" : objectKey;
        sha256 = sha256 == null ? "" : sha256;
        size = Math.max(0, size);
        contentType = contentType == null ? "application/octet-stream" : contentType;
    }
}
