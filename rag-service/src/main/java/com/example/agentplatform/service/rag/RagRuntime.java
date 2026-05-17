package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.Vector;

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

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.text.BreakIterator;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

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
                redisCache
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
}
