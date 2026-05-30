package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.RerankResult;

import java.util.List;

public interface RagReranker {
    List<RerankResult> rerank(String query, List<String> documents);
}
