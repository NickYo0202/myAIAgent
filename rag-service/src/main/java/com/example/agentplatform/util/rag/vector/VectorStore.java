package com.example.agentplatform.util.rag.vector;

import com.example.agentplatform.domain.rag.Vector;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

public interface VectorStore {
    public void add(KnowledgeChunk chunk, Vector embedding);

    default void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
        if (chunks == null || embeddings == null || chunks.size() != embeddings.size()) {
            throw new IllegalArgumentException("向量批次的 chunk 与 embedding 数量不一致。");
        }
        for (int index = 0; index < chunks.size(); index++) {
            add(chunks.get(index), embeddings.get(index));
        }
    }

    default boolean flushAndVerify(String generationId, int expectedCount) {
        return true;
    }

    default void deleteGeneration(String generationId) {
    }

    public List<KnowledgeChunk> search(String question, Vector queryVector, int topK);

    default List<KnowledgeChunk> search(String question,
                                        Vector queryVector,
                                        int topK,
                                        String ownerUserId,
                                        String kbId,
                                        Set<String> activeGenerationIds) {
        Set<String> generations = activeGenerationIds == null ? Set.of() : activeGenerationIds;
        return search(question, queryVector, topK).stream()
                .filter(chunk -> ownerUserId == null || ownerUserId.equals(chunk.ownerUserId()))
                .filter(chunk -> kbId == null || kbId.equals(chunk.kbId()))
                .filter(chunk -> generations.isEmpty() || generations.contains(chunk.generationId()))
                .toList();
    }

    default List<KnowledgeChunk> search(String question,
                                        Vector queryVector,
                                        int topK,
                                        String ownerUserId,
                                        String kbId,
                                        Set<String> activeGenerationIds,
                                        Set<String> activeChunkIds) {
        Set<String> ids = activeChunkIds == null ? Set.of() : activeChunkIds;
        return search(question, queryVector, topK, ownerUserId, kbId, activeGenerationIds).stream()
                .filter(chunk -> ids.isEmpty() || ids.contains(chunk.id()))
                .toList();
    }

    public void deleteByDocumentId(String documentId);
}
