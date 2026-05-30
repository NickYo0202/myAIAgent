package com.example.agentplatform.service.rag;

public record RagRetrieveCacheConfig(String fusionMode, int rrfK, boolean rerankerEnabled, String rerankerModel) {
    public static RagRetrieveCacheConfig legacyWeighted() {
        return new RagRetrieveCacheConfig("weighted", 0, false, "");
    }

    public static RagRetrieveCacheConfig rrf(int rrfK, boolean rerankerEnabled, String rerankerModel) {
        return new RagRetrieveCacheConfig("rrf", rrfK, rerankerEnabled, rerankerModel == null ? "" : rerankerModel);
    }
}
