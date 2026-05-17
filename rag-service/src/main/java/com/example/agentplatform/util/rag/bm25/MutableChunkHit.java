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

public class MutableChunkHit {
    final String chunkId;
    final String docId;
    final String content;
    final String source;
    final String section;
    final int page;
    final int chunkIndex;
    public double vectorScore;
    public double keywordScore;

    private MutableChunkHit(String chunkId, String docId, String content, String source, String section, int page, int chunkIndex) {
        this.chunkId = chunkId;
        this.docId = docId;
        this.content = content;
        this.source = source;
        this.section = section;
        this.page = page;
        this.chunkIndex = chunkIndex;
    }

    public static MutableChunkHit from(KnowledgeChunk chunk) {
        MutableChunkHit hit = new MutableChunkHit(chunk.id(), chunk.documentId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex());
        hit.vectorScore = chunk.score();
        return hit;
    }

    public MutableChunkHit withScores(double vectorScore, double keywordScore) {
        this.vectorScore = vectorScore;
        this.keywordScore = keywordScore;
        return this;
    }

    public ChunkHit toHit(String query, double denseWeight, double bm25Weight) {
        double overlap = lexicalOverlap(query, content);
        double totalWeight = Math.max(0.01, denseWeight + bm25Weight + 0.10);
        double combinedScore = (vectorScore * denseWeight + keywordScore * bm25Weight + overlap * 0.10) / totalWeight;
        double rerankScore = Math.min(1.0, Math.max(keywordScore, combinedScore));
        return new ChunkHit(chunkId, docId, "default", content, source, section, page, chunkIndex, vectorScore, keywordScore, rerankScore);
    }

    private double lexicalOverlap(String query, String content) {
        Set<String> queryTokens = new HashSet<>(Tokenizer.tokens(query));
        if (queryTokens.isEmpty()) {
            return 0;
        }
        Set<String> contentTokens = new HashSet<>(Tokenizer.tokens(content));
        long matches = queryTokens.stream().filter(contentTokens::contains).count();
        return (double) matches / queryTokens.size();
    }
}
