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
import java.util.concurrent.ConcurrentHashMap;

public class InMemoryVectorStore implements VectorStore {
    private final Map<String, IndexedChunk> chunks = new ConcurrentHashMap<>();
    private final SimpleReranker reranker;

    public InMemoryVectorStore(SimpleReranker reranker) {
        this.reranker = reranker;
    }

    @Override
    public void add(KnowledgeChunk chunk, Vector embedding) {
        chunks.put(chunk.id(), new IndexedChunk(chunk, embedding));
    }

    @Override
    public List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        List<ScoredChunk> vectorHits = chunks.values().stream()
                .map(indexed -> new ScoredChunk(indexed.chunk(), cosine(queryVector.values(), indexed.embedding().values())))
                .filter(hit -> hit.score() > 0.0)
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .limit(Math.max(topK * 3L, topK))
                .toList();
        return reranker.rerank(question, vectorHits).stream()
                .limit(topK)
                .map(hit -> hit.chunk().withScore(hit.score()))
                .toList();
    }

    @Override
    public void deleteByDocumentId(String documentId) {
        chunks.entrySet().removeIf(entry -> entry.getValue().chunk().documentId().equals(documentId));
    }

    @Override
    public void deleteGeneration(String generationId) {
        chunks.entrySet().removeIf(entry -> entry.getValue().chunk().generationId().equals(generationId));
    }

    private double cosine(double[] left, double[] right) {
        if (left.length != right.length) {
            return 0;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        if (leftNorm == 0 || rightNorm == 0) {
            return 0;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }
}
