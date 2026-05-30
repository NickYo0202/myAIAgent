package com.example.agentplatform.service.rag;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.rerank.BgeRerankerClient;
import com.example.agentplatform.util.rag.vector.*;

import org.springframework.web.bind.annotation.*;

import java.util.*;

public class RagRuntime {
    private final KnowledgeBase knowledgeBase;
    private final String answerMode;

    private RagRuntime(KnowledgeBase knowledgeBase, String answerMode) {
        this.knowledgeBase = knowledgeBase;
        this.answerMode = answerMode == null || answerMode.isBlank() ? "llm" : answerMode.trim();
    }

    static RagRuntime fromEnv(RagMapper ragMapper, String answerMode, RagRedisCache redisCache) {
        EmbeddingModel localEmbedding = new LocalEmbeddingModel();
        EmbeddingModel embeddingModel = "bge".equalsIgnoreCase(envOrDefault("RAG_EMBEDDING_PROVIDER", "local"))
                ? new FallbackEmbeddingModel(new BgeEmbeddingModel(), localEmbedding)
                : localEmbedding;
        embeddingModel = new CachedEmbeddingModel(embeddingModel, redisCache, envOrDefault("RAG_EMBEDDING_MODEL", envOrDefault("BGE_MODEL", "local")));
        InMemoryVectorStore fallbackStore = new InMemoryVectorStore(new SimpleReranker());
        VectorStore vectorStore = "milvus".equalsIgnoreCase(envOrDefault("RAG_VECTOR_STORE", "local"))
                ? new FallbackVectorStore(new MilvusVectorStore(embeddingModel.dimensions()), fallbackStore)
                : fallbackStore;
        boolean rerankerEnabled = booleanEnvOrDefault("RAG_RERANK_ENABLED", true);
        String rerankerModel = envOrDefault("RAG_RERANK_MODEL", "bge-reranker-base");
        RagReranker reranker = rerankerEnabled
                ? new BgeRerankerClient(
                envOrDefault("RAG_RERANK_BASE_URL", "http://bge-service:81/v1"),
                rerankerModel,
                intEnvOrDefault("RAG_RERANK_TIMEOUT_SECONDS", 30))
                : new NoopRagReranker();
        return new RagRuntime(new KnowledgeBase(
                new Chunker(),
                embeddingModel,
                vectorStore,
                DocumentCatalog.fromEnv(ragMapper),
                ChunkCatalog.fromEnv(ragMapper),
                EvalCatalog.fromEnv(ragMapper),
                intEnvOrDefault("RAG_CHUNK_SIZE", 512),
                intEnvOrDefault("RAG_CHUNK_OVERLAP", 80),
                doubleEnvOrDefault("RAG_HYBRID_DENSE_WEIGHT", 0.65),
                doubleEnvOrDefault("RAG_HYBRID_BM25_WEIGHT", 0.35),
                doubleEnvOrDefault("RAG_MIN_SCORE", 0.65),
                redisCache,
                intEnvOrDefault("RAG_RRF_K", 60),
                rerankerEnabled,
                rerankerModel,
                intEnvOrDefault("RAG_RERANK_CANDIDATE_TOP_N", 40),
                reranker
        ), answerMode);
    }

    public KnowledgeBase knowledgeBase() {
        return knowledgeBase;
    }

    public String answerMode() {
        return answerMode;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }

    private static int intEnvOrDefault(String name, int fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static double doubleEnvOrDefault(String name, double fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static boolean booleanEnvOrDefault(String name, boolean fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        if (value.isBlank()) {
            return fallback;
        }
        return "true".equalsIgnoreCase(value) || "1".equals(value) || "yes".equalsIgnoreCase(value);
    }
}
