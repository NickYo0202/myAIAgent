package com.example.agentplatform.util.rag.storage;

import com.example.agentplatform.domain.rag.StoredDocumentObject;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public class MinioDocumentObjectStore implements DocumentObjectStore {
    private static final long MIN_PART_SIZE = 5L * 1024 * 1024;
    private final MinioClient client;
    private final String bucket;
    private volatile boolean bucketReady;

    public MinioDocumentObjectStore(String endpoint,
                                    String accessKey,
                                    String secretKey,
                                    String bucket) {
        this.client = MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
        this.bucket = bucket == null || bucket.isBlank() ? "rag-documents" : bucket;
    }

    @Override
    public StoredDocumentObject save(String objectKey,
                                     String contentType,
                                     InputStream input,
                                     long size) throws IOException {
        validateKey(objectKey);
        ensureBucket();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            DigestInputStream digestInput = new DigestInputStream(input, digest);
            long objectSize = size >= 0 ? size : -1;
            long partSize = size >= 0 ? -1 : MIN_PART_SIZE;
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(digestInput, objectSize, partSize)
                    .contentType(contentType)
                    .build());
            return new StoredDocumentObject(bucket, objectKey,
                    HexFormat.of().formatHex(digest.digest()), Math.max(0, size), contentType);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JDK 不支持 SHA-256。", exception);
        } catch (Exception exception) {
            throw new IOException("保存原始文档到 MinIO 失败：" + exception.getMessage(), exception);
        }
    }

    @Override
    public InputStream open(String objectKey) throws IOException {
        validateKey(objectKey);
        ensureBucket();
        try {
            GetObjectResponse response = client.getObject(GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
            return response;
        } catch (Exception exception) {
            throw new IOException("读取 MinIO 原始文档失败：" + exception.getMessage(), exception);
        }
    }

    @Override
    public boolean exists(String objectKey) {
        try (InputStream ignored = open(objectKey)) {
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    @Override
    public void delete(String objectKey) throws IOException {
        validateKey(objectKey);
        ensureBucket();
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (Exception exception) {
            throw new IOException("删除 MinIO 原始文档失败：" + exception.getMessage(), exception);
        }
    }

    private synchronized void ensureBucket() throws IOException {
        if (bucketReady) {
            return;
        }
        try {
            boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
            bucketReady = true;
        } catch (Exception exception) {
            throw new IOException("初始化 MinIO 文档桶失败：" + exception.getMessage(), exception);
        }
    }

    private void validateKey(String objectKey) {
        if (objectKey == null || objectKey.isBlank() || objectKey.startsWith("/")
                || objectKey.contains("..") || objectKey.contains("\\")) {
            throw new IllegalArgumentException("非法对象键。");
        }
    }
}
