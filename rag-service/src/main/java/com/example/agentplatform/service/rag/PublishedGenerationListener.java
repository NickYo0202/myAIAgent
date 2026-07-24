package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.RagDocumentRecord;

import java.util.List;

public interface PublishedGenerationListener {
    void published(RagDocumentRecord document, List<KnowledgeChunk> chunks);

    static PublishedGenerationListener noop() {
        return (document, chunks) -> {
        };
    }
}
