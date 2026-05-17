package com.example.agentplatform.business.application.rag;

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

record DocumentSource(String id, String name, String contentType, String content, Instant createTime) {
}

record DocumentIngestRequest(String name, String content) {
}

record DocumentIngestResult(String documentId, String name, int chunkCount, List<String> chunkIds) {
}

record DocumentDeleteResult(String documentId, String name, int deletedChunks) {
}

record DocumentSummary(String documentId, String name, String contentType, int chunkCount, Instant createTime) {
}

record RagQuery(String question, int topK) {
}

record KnowledgeChunk(String id, String documentId, String kbId, String source, String title, String section, int page, int chunkIndex, String content, List<String> tags, int tokenCount, Map<String, Object> metadata, String vectorId, String sparseVectorId, double score) {
    KnowledgeChunk(String id, String documentId, String source, int chunkIndex, String content, double score) {
        this(id, documentId, "default", source, "", "", 0, chunkIndex, content, List.of(), Math.max(1, Tokenizer.tokens(content).size()), Map.of(), id, "", score);
    }

    public KnowledgeChunk {
        kbId = kbId == null || kbId.isBlank() ? "default" : kbId;
        source = source == null ? "" : source;
        title = title == null ? "" : title;
        section = section == null ? "" : section;
        content = content == null ? "" : content;
        tags = tags == null ? List.of() : List.copyOf(tags);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        vectorId = vectorId == null || vectorId.isBlank() ? id : vectorId;
        sparseVectorId = sparseVectorId == null ? "" : sparseVectorId;
        tokenCount = tokenCount <= 0 ? Math.max(1, Tokenizer.tokens(content).size()) : tokenCount;
    }

    KnowledgeChunk withScore(double newScore) {
        return new KnowledgeChunk(id, documentId, kbId, source, title, section, page, chunkIndex, content, tags, tokenCount, metadata, vectorId, sparseVectorId, newScore);
    }
}

record RagAnswer(String answer, List<KnowledgeChunk> sources) {
}

record RetrieveRequest(Long userId, String kbId, String sessionId, String originalQuery, String rewrittenQuery, Integer vectorTopN, Integer keywordTopN, Integer finalTopK) {
}

record ChunkHit(String chunkId, String docId, String kbId, String content, String source, String section, int page, int chunkIndex, double vectorScore, double keywordScore, double rerankScore) {
    KnowledgeChunk toKnowledgeChunk() {
        return new KnowledgeChunk(chunkId, docId, kbId, source, "", section, page, chunkIndex, content, List.of(), Math.max(1, Tokenizer.tokens(content).size()), Map.of(), chunkId, "", rerankScore);
    }
}

record RerankRequest(String query, List<ChunkHit> chunks, int finalTopK) {
}

record CompressRequest(String query, List<ChunkHit> chunks) {
}

record CompressedContext(String context, List<ChunkHit> sources) {
}

record GroundingCheckRequest(String question, String answer, List<KnowledgeChunk> sources) {
}

record GroundingCheckResult(String result, List<String> unsupportedClaims, String suggestion) {
}

record RagEvaluationRequest(String kbId, String datasetId, Integer vectorTopN, Integer keywordTopN, Integer finalTopK, List<RagEvalQuestion> questions) {
}

record RagEvalQuestion(String question, List<String> expectedChunkIds, List<String> answerKeywords) {
}

record RagEvaluationResult(int total, double hitRateAtK, double recallAtK, double mrr, List<RagEvaluationItem> items) {
}

record RagEvaluationItem(String question, boolean hit, int firstRank, double recall, List<String> returnedChunkIds) {
}

record RagEvalDatasetCreateRequest(String kbId, String name, String description, List<RagEvalQuestion> questions) {
}

record RagEvalDataset(String datasetId, String kbId, String name, String description, Instant createTime, int questionCount) {
}

record Vector(double[] values) {
}

