package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.ParsedDocument;

import java.util.List;
import java.util.Set;

public final class NoopSemanticBoundaryRefiner implements SemanticBoundaryRefiner {
    @Override
    public Set<String> boundaryAfter(ParsedDocument document, List<SemanticBoundaryUnit> units) {
        return Set.of();
    }

    @Override
    public boolean enabled() {
        return false;
    }
}
