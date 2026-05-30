package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.RerankResult;

import java.util.List;

public class NoopRagReranker implements RagReranker {
    @Override
    public List<RerankResult> rerank(String query, List<String> documents) {
        return List.of();
    }
}
