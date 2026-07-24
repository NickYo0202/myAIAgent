package com.example.agentplatform.service.rag;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class ChunkStorageIds {
    private ChunkStorageIds() {
    }

    static String forGeneration(String generationId, String logicalChunkId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((generationId + ":" + logicalChunkId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前 JRE 不支持 SHA-256。", exception);
        }
    }
}
