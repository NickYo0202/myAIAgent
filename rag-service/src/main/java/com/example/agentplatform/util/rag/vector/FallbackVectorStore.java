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

public class FallbackVectorStore implements VectorStore {
    private final VectorStore primary;
    private final VectorStore fallback;

    public FallbackVectorStore(VectorStore primary, VectorStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public void add(KnowledgeChunk chunk, Vector embedding) {
        fallback.add(chunk, embedding);
        try {
            primary.add(chunk, embedding);
        } catch (Exception ignored) {
            // Milvus 未就绪时保持本地索引可用。
        }
    }

    @Override
    public List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        List<KnowledgeChunk> fallbackHits = fallback.search(question, queryVector, topK);
        if (!fallbackHits.isEmpty()) {
            return fallbackHits;
        }
        try {
            return primary.search(question, queryVector, topK);
        } catch (Exception ignored) {
            // Milvus 查询失败时回退本地索引。
            return List.of();
        }
    }

    @Override
    public void deleteByDocumentId(String documentId) {
        try {
            primary.deleteByDocumentId(documentId);
        } finally {
            fallback.deleteByDocumentId(documentId);
        }
    }
}
