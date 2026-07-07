package com.example.agentplatform.domain.rag;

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

public record KnowledgeChunk(String id, String documentId, String kbId, String source, String title, String section,
                             int page, int chunkIndex, String content, List<String> tags, int tokenCount,
                             Map<String, Object> metadata, String vectorId, String sparseVectorId, double score,
                             String ownerUserId, String visibility) {
    public KnowledgeChunk(String id, String documentId, String source, int chunkIndex, String content, double score) {
        this(id, documentId, "default", source, "", "", 0, chunkIndex, content, List.of(), Math.max(1, Tokenizer.tokens(content).size()), Map.of(), id, "", score);
    }

    public KnowledgeChunk(String id, String documentId, String kbId, String source, String title, String section,
                          int page, int chunkIndex, String content, List<String> tags, int tokenCount,
                          Map<String, Object> metadata, String vectorId, String sparseVectorId, double score) {
        this(id, documentId, kbId, source, title, section, page, chunkIndex, content, tags, tokenCount, metadata,
                vectorId, sparseVectorId, score, "legacy-user", "PRIVATE");
    }

    public KnowledgeChunk {
        kbId = kbId == null || kbId.isBlank() ? "default" : kbId;
        source = source == null ? "" : source;
        title = title == null ? "" : title;
        section = section == null ? "" : section;
        content = content == null ? "" : content;
        tags = tags == null ? List.of() : List.copyOf(tags);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        vectorId = vectorId == null || vectorId.isBlank() ? id : vectorId;
        sparseVectorId = sparseVectorId == null ? "" : sparseVectorId;
        tokenCount = tokenCount <= 0 ? Math.max(1, Tokenizer.tokens(content).size()) : tokenCount;
        ownerUserId = ownerUserId == null || ownerUserId.isBlank() ? "legacy-user" : ownerUserId.trim();
        visibility = visibility == null || visibility.isBlank() ? "PRIVATE" : visibility.trim().toUpperCase(Locale.ROOT);
    }

    public KnowledgeChunk withScore(double newScore) {
        return new KnowledgeChunk(id, documentId, kbId, source, title, section, page, chunkIndex, content, tags, tokenCount, metadata, vectorId, sparseVectorId, newScore, ownerUserId, visibility);
    }
}
