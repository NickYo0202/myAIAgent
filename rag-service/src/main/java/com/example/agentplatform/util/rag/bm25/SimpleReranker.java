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

public class SimpleReranker {
    public List<ScoredChunk> rerank(String question, List<ScoredChunk> candidates) {
        Set<String> queryTokens = new HashSet<>(Tokenizer.tokens(question));
        return candidates.stream()
                .map(candidate -> {
                    Set<String> chunkTokens = new HashSet<>(Tokenizer.tokens(candidate.chunk().content()));
                    chunkTokens.retainAll(queryTokens);
                    double lexicalBoost = queryTokens.isEmpty() ? 0 : (double) chunkTokens.size() / queryTokens.size();
                    double finalScore = candidate.score() * 0.75 + lexicalBoost * 0.25;
                    return new ScoredChunk(candidate.chunk(), finalScore);
                })
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .toList();
    }
}
