package com.example.agentplatform.util.rag.storage;

import com.example.agentplatform.domain.rag.StoredDocumentObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class InMemoryDocumentObjectStore implements DocumentObjectStore {
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();

    @Override
    public StoredDocumentObject save(String objectKey,
                                     String contentType,
                                     InputStream input,
                                     long size) throws IOException {
        byte[] bytes = input.readAllBytes();
        objects.put(objectKey, bytes);
        return new StoredDocumentObject("memory", objectKey, sha256(bytes), bytes.length, contentType);
    }

    @Override
    public InputStream open(String objectKey) {
        byte[] bytes = objects.get(objectKey);
        if (bytes == null) {
            throw new IllegalArgumentException("原始文档对象不存在：" + objectKey);
        }
        return new ByteArrayInputStream(bytes);
    }

    @Override
    public boolean exists(String objectKey) {
        return objects.containsKey(objectKey);
    }

    @Override
    public void delete(String objectKey) {
        objects.remove(objectKey);
    }

    private String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JDK 不支持 SHA-256。", exception);
        }
    }
}
