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

public class KnowledgeBase {
    private final Map<String, DocumentSummary> documents = new ConcurrentHashMap<>();
    private final Chunker chunker;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;
    private final DocumentCatalog documentCatalog;
    private final ChunkCatalog chunkCatalog;
    private final EvalCatalog evalCatalog;
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final Bm25Index bm25Index = new Bm25Index();
    private final int chunkSize;
    private final int chunkOverlap;
    private final double denseWeight;
    private final double bm25Weight;
    private final double minScore;
    private final RagRedisCache redisCache;

    public KnowledgeBase(Chunker chunker, EmbeddingModel embeddingModel, VectorStore vectorStore, DocumentCatalog documentCatalog, ChunkCatalog chunkCatalog, EvalCatalog evalCatalog, int chunkSize, int chunkOverlap, double denseWeight, double bm25Weight, double minScore, RagRedisCache redisCache) {
        this.chunker = chunker;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.documentCatalog = documentCatalog;
        this.chunkCatalog = chunkCatalog;
        this.evalCatalog = evalCatalog;
        this.chunkSize = Math.max(120, chunkSize);
        this.chunkOverlap = Math.max(0, Math.min(chunkOverlap, this.chunkSize / 2));
        this.denseWeight = denseWeight;
        this.bm25Weight = bm25Weight;
        this.minScore = minScore;
        this.redisCache = redisCache;
        restoreDocuments();
        restoreChunks();
        bm25Index.rebuild(chunks.values());
    }

    public DocumentIngestResult ingest(DocumentSource source) {
        List<ChunkDraft> drafts = chunker.split(source, chunkSize, chunkOverlap);
        List<String> chunkIds = new ArrayList<>();
        for (int i = 0; i < drafts.size(); i++) {
            ChunkDraft draft = drafts.get(i);
            String chunkId = UUID.randomUUID().toString();
            KnowledgeChunk chunk = new KnowledgeChunk(
                    chunkId,
                    source.id(),
                    "default",
                    source.name(),
                    draft.title(),
                    draft.section(),
                    draft.page(),
                    i + 1,
                    draft.content(),
                    draft.tags(),
                    draft.tokenCount(),
                    draft.metadata(),
                    chunkId,
                    "",
                    0.0
            );
            vectorStore.add(chunk, embeddingModel.embed(draft.content()));
            chunks.put(chunkId, chunk);
            chunkIds.add(chunkId);
        }
        documents.put(source.id(), new DocumentSummary(source.id(), source.name(), source.contentType(), drafts.size(), source.createTime()));
        bm25Index.rebuild(chunks.values());
        persistDocuments();
        persistChunks();
        redisCache.incrementKbVersion("default");
        return new DocumentIngestResult(source.id(), source.name(), drafts.size(), chunkIds);
    }

    public List<ChunkHit> retrieve(RetrieveRequest request) {
        String query = expandQuery(firstNotBlank(request.rewrittenQuery(), request.originalQuery()));
        int vectorTopN = positiveOrDefault(request.vectorTopN(), 20);
        int keywordTopN = positiveOrDefault(request.keywordTopN(), 20);
        int finalTopK = Math.min(positiveOrDefault(request.finalTopK(), 5), 12);
        if (query.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        String kbId = firstNotBlank(request.kbId(), "default");
        Optional<List<ChunkHit>> cached = redisCache.getRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK);
        if (cached.isPresent()) {
            return cached.get();
        }
        // 混合检索把 dense 向量召回和 BM25 关键词召回合并，再按配置权重融合，兼顾语义相似和精确字段命中。
        Map<String, MutableChunkHit> merged = new LinkedHashMap<>();
        for (KnowledgeChunk chunk : search(query, vectorTopN)) {
            MutableChunkHit hit = merged.computeIfAbsent(chunk.id(), id -> MutableChunkHit.from(chunk));
            hit.vectorScore = Math.max(hit.vectorScore, normalizeScore(chunk.score()));
        }
        for (ChunkHit bm25Hit : bm25Search(query, keywordTopN)) {
            MutableChunkHit hit = merged.computeIfAbsent(bm25Hit.chunkId(), id -> MutableChunkHit.from(bm25Hit.toKnowledgeChunk()));
            hit.keywordScore = Math.max(hit.keywordScore, bm25Hit.keywordScore());
        }
        List<ChunkHit> hits = merged.values().stream()
                .map(hit -> hit.toHit(query, denseWeight, bm25Weight))
                .filter(hit -> hit.rerankScore() >= minScore)
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(finalTopK)
                .toList();
        redisCache.putRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, hits);
        return hits;
    }

    public List<ChunkHit> rerank(String query, List<ChunkHit> inputChunks, int finalTopK) {
        if (inputChunks == null || inputChunks.isEmpty()) {
            return List.of();
        }
        int limit = Math.min(positiveOrDefault(finalTopK, 5), inputChunks.size());
        return inputChunks.stream()
                .map(hit -> MutableChunkHit.from(hit.toKnowledgeChunk()).withScores(hit.vectorScore(), hit.keywordScore()).toHit(query, denseWeight, bm25Weight))
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(limit)
                .toList();
    }

    public RagEvaluationResult evaluate(RagEvaluationRequest request) {
        List<RagEvalQuestion> questions = request.questions() == null ? List.of() : request.questions();
        if (questions.isEmpty() && request.datasetId() != null && !request.datasetId().isBlank()) {
            questions = evalCatalog.questions(request.datasetId());
        }
        if (questions.isEmpty()) {
            return new RagEvaluationResult(0, 0, 0, 0, List.of());
        }
        int hitCount = 0;
        double recallSum = 0;
        double reciprocalRankSum = 0;
        List<RagEvaluationItem> items = new ArrayList<>();
        for (RagEvalQuestion question : questions) {
            RetrieveRequest retrieveRequest = new RetrieveRequest(null, request.kbId(), null, question.question(), question.question(), request.vectorTopN(), request.keywordTopN(), request.finalTopK());
            List<ChunkHit> hits = retrieve(retrieveRequest);
            Set<String> expected = new HashSet<>(question.expectedChunkIds() == null ? List.of() : question.expectedChunkIds());
            boolean hit = false;
            int firstRank = 0;
            int matched = 0;
            for (int i = 0; i < hits.size(); i++) {
                if (expected.contains(hits.get(i).chunkId())) {
                    matched++;
                    if (!hit) {
                        hit = true;
                        firstRank = i + 1;
                    }
                }
            }
            boolean keywordHit = expected.isEmpty() && question.answerKeywords() != null && !question.answerKeywords().isEmpty()
                    && hits.stream().anyMatch(result -> question.answerKeywords().stream().anyMatch(keyword -> result.content().contains(keyword)));
            if (hit || keywordHit) {
                hitCount++;
                reciprocalRankSum += firstRank == 0 ? 1.0 : 1.0 / firstRank;
            }
            double recall = expected.isEmpty() ? (keywordHit ? 1.0 : 0.0) : (double) matched / expected.size();
            recallSum += recall;
            items.add(new RagEvaluationItem(question.question(), hit || keywordHit, firstRank, recall, hits.stream().map(ChunkHit::chunkId).toList()));
        }
        int total = questions.size();
        return new RagEvaluationResult(total, (double) hitCount / total, recallSum / total, reciprocalRankSum / total, items);
    }

    public RagEvalDataset createDataset(RagEvalDatasetCreateRequest request) {
        return evalCatalog.createDataset(blankToDefault(request.kbId(), "default"), blankToDefault(request.name(), "未命名评测集"), blankToDefault(request.description(), ""), request.questions());
    }

    public List<RagEvalDataset> datasets() {
        return evalCatalog.datasets();
    }

    public List<RagEvalQuestion> datasetQuestions(String datasetId) {
        return evalCatalog.questions(datasetId);
    }

    public List<KnowledgeChunk> search(String question, int topK) {
        if (question == null || question.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return vectorStore.search(question, embeddingModel.embed(question), Math.max(topK * 5, topK))
                .stream()
                .map(chunk -> chunks.getOrDefault(chunk.id(), chunk).withScore(chunk.score()))
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .limit(topK)
                .toList();
    }

    public List<DocumentSummary> documents() {
        return documents.values().stream()
                .sorted(Comparator.comparing(DocumentSummary::createTime).reversed())
                .toList();
    }

    public List<KnowledgeChunk> allChunks() {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return chunks.values().stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList();
    }

    public DocumentDeleteResult delete(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("文档 ID 不能为空。");
        }
        DocumentSummary existing = documents.get(documentId);
        if (existing == null) {
            throw new IllegalArgumentException("文档不存在或已删除。");
        }
        vectorStore.deleteByDocumentId(documentId);
        documents.remove(documentId);
        chunks.entrySet().removeIf(entry -> entry.getValue().documentId().equals(documentId));
        bm25Index.rebuild(chunks.values());
        persistDocuments();
        persistChunks();
        redisCache.incrementKbVersion("default");
        return new DocumentDeleteResult(documentId, existing.name(), existing.chunkCount());
    }

    private List<ChunkHit> bm25Search(String query, int topK) {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return bm25Index.search(query, topK).stream()
                .map(hit -> hit.chunk().withScore(hit.score()))
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .map(chunk -> new ChunkHit(chunk.id(), chunk.documentId(), chunk.kbId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex(), 0, chunk.score(), chunk.score()))
                .toList();
    }

    private double normalizeScore(double score) {
        if (Double.isNaN(score) || Double.isInfinite(score)) {
            return 0;
        }
        return Math.max(0, Math.min(1, score));
    }

    private String expandQuery(String query) {
        if (query == null || query.isBlank()) {
            return "";
        }
        String expanded = query;
        if (query.contains("电话") || query.contains("联系") || query.contains("手机")) {
            expanded += " 电话 手机 联系方式 邮箱";
        }
        if (query.contains("项目") || query.contains("经历") || query.contains("做过")) {
            expanded += " 项目经历 核心职责 技术栈 工作经历";
        }
        if (query.contains("技术") || query.contains("熟悉") || query.contains("会哪些") || query.contains("能力")) {
            expanded += " 专业技能 技术栈 熟悉 掌握 开发框架";
        }
        if (query.contains("后端") || query.contains("开发经验")) {
            expanded += " JAVA开发 后端开发 SpringBoot Springcloud 微服务";
        }
        return expanded;
    }

    private String firstNotBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? "" : second.trim();
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private int positiveOrDefault(Integer value, int fallback) {
        return value == null || value <= 0 ? fallback : value;
    }

    private int positiveOrDefault(int value, int fallback) {
        return value <= 0 ? fallback : value;
    }

    private void restoreDocuments() {
        documentCatalog.load().forEach(summary -> documents.put(summary.documentId(), summary));
    }

    private void restoreChunks() {
        chunkCatalog.load().forEach(chunk -> chunks.put(chunk.id(), chunk));
    }

    private void persistDocuments() {
        documentCatalog.save(documents());
    }

    private void persistChunks() {
        chunkCatalog.save(chunks.values().stream()
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList());
    }
}
