package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.ParsedDocument;

import java.util.List;
import java.util.Set;

public interface SemanticBoundaryRefiner {
    /**
     * Returns unit IDs after which a boundary should be preferred. Implementations may only select
     * IDs from {@code unitIds}; source content is never returned or rewritten.
     */
    Set<String> boundaryAfter(ParsedDocument document, List<SemanticBoundaryUnit> units);

    default boolean enabled() {
        return true;
    }
}
