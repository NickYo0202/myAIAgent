package com.example.agentplatform.util.rag.bm25;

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

public class MutableChunkHit {
    final String chunkId;
    final String docId;
    final String content;
    final String source;
    final String section;
    final int page;
    final int chunkIndex;
    public double vectorScore;
    public double keywordScore;

    private MutableChunkHit(String chunkId, String docId, String content, String source, String section, int page, int chunkIndex) {
        this.chunkId = chunkId;
        this.docId = docId;
        this.content = content;
        this.source = source;
        this.section = section;
        this.page = page;
        this.chunkIndex = chunkIndex;
    }

    public static MutableChunkHit from(KnowledgeChunk chunk) {
        MutableChunkHit hit = new MutableChunkHit(chunk.id(), chunk.documentId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex());
        hit.vectorScore = chunk.score();
        return hit;
    }

    public MutableChunkHit withScores(double vectorScore, double keywordScore) {
        this.vectorScore = vectorScore;
        this.keywordScore = keywordScore;
        return this;
    }

    public ChunkHit toHit(String query, double denseWeight, double bm25Weight) {
        double overlap = lexicalOverlap(query, content);
        double totalWeight = Math.max(0.01, denseWeight + bm25Weight + 0.10);
        double combinedScore = (vectorScore * denseWeight + keywordScore * bm25Weight + overlap * 0.10) / totalWeight;
        double rerankScore = Math.min(1.0, Math.max(keywordScore, combinedScore));
        return new ChunkHit(chunkId, docId, "default", content, source, section, page, chunkIndex, vectorScore, keywordScore, rerankScore);
    }

    private double lexicalOverlap(String query, String content) {
        Set<String> queryTokens = new HashSet<>(Tokenizer.tokens(query));
        if (queryTokens.isEmpty()) {
            return 0;
        }
        Set<String> contentTokens = new HashSet<>(Tokenizer.tokens(content));
        long matches = queryTokens.stream().filter(contentTokens::contains).count();
        return (double) matches / queryTokens.size();
    }
}
