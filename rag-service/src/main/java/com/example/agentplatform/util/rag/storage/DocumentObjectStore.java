package com.example.agentplatform.util.rag.storage;

import com.example.agentplatform.domain.rag.StoredDocumentObject;

import java.io.IOException;
import java.io.InputStream;

public interface DocumentObjectStore {
    StoredDocumentObject save(String objectKey, String contentType, InputStream input, long size) throws IOException;

    InputStream open(String objectKey) throws IOException;

    boolean exists(String objectKey);

    default void delete(String objectKey) throws IOException {
    }
}
