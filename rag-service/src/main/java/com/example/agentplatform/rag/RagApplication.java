package com.example.agentplatform.rag;

import com.example.agentplatform.common.ApiResponse;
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

@SpringBootApplication
@ConfigurationPropertiesScan(basePackages = "com.example.agentplatform")
public class RagApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }

    @Bean
    RagRuntime ragRuntime(RagMapper ragMapper, @Value("${rag.answer.mode:llm}") String answerMode, RagRedisCache redisCache) {
        return RagRuntime.fromEnv(ragMapper, answerMode, redisCache);
    }
}

@RestController
@RequestMapping("/api/rag")
class RagController {
    private final DocumentParser documentParser = new DocumentParser();
    private final KnowledgeBase knowledgeBase;
    private final RagAnswerGenerator answerGenerator;

    RagController(RagRuntime ragRuntime) {
        this.knowledgeBase = ragRuntime.knowledgeBase();
        this.answerGenerator = new RagAnswerGenerator(ragRuntime.answerMode());
    }

    @PostMapping("/documents")
    ApiResponse<DocumentIngestResult> ingestText(@RequestBody DocumentIngestRequest request) {
        DocumentSource source = new DocumentSource(
                UUID.randomUUID().toString(),
                blankToDefault(request.name(), "manual-input.md"),
                "text/plain",
                blankToDefault(request.content(), ""),
                Instant.now()
        );
        return ApiResponse.success(knowledgeBase.ingest(source));
    }

    @PostMapping(value = "/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResponse<DocumentIngestResult> upload(@RequestPart("file") MultipartFile file) throws IOException {
        DocumentSource source = documentParser.parse(file);
        return ApiResponse.success(knowledgeBase.ingest(source));
    }

    @GetMapping("/documents")
    ApiResponse<List<DocumentSummary>> documents() {
        return ApiResponse.success(knowledgeBase.documents());
    }

    @PostMapping("/retrieve")
    ApiResponse<List<ChunkHit>> retrieve(@RequestBody RetrieveRequest request) {
        return ApiResponse.success(knowledgeBase.retrieve(request));
    }

    @PostMapping("/rerank")
    ApiResponse<List<ChunkHit>> rerank(@RequestBody RerankRequest request) {
        return ApiResponse.success(knowledgeBase.rerank(request.query(), request.chunks(), request.finalTopK()));
    }

    @PostMapping("/compress")
    ApiResponse<CompressedContext> compress(@RequestBody CompressRequest request) {
        return ApiResponse.success(new ContextCompressor().compress(request.query(), request.chunks()));
    }

    @PostMapping("/evaluate")
    ApiResponse<RagEvaluationResult> evaluate(@RequestBody RagEvaluationRequest request) {
        return ApiResponse.success(knowledgeBase.evaluate(request));
    }

    @PostMapping("/eval/datasets")
    ApiResponse<RagEvalDataset> createDataset(@RequestBody RagEvalDatasetCreateRequest request) {
        return ApiResponse.success(knowledgeBase.createDataset(request));
    }

    @GetMapping("/eval/datasets")
    ApiResponse<List<RagEvalDataset>> datasets() {
        return ApiResponse.success(knowledgeBase.datasets());
    }

    @GetMapping("/eval/datasets/{datasetId}/questions")
    ApiResponse<List<RagEvalQuestion>> datasetQuestions(@PathVariable("datasetId") String datasetId) {
        return ApiResponse.success(knowledgeBase.datasetQuestions(datasetId));
    }

    @DeleteMapping("/documents/{documentId}")
    ApiResponse<DocumentDeleteResult> deleteDocument(@PathVariable("documentId") String documentId) {
        return ApiResponse.success(knowledgeBase.delete(documentId));
    }

    @PostMapping("/query")
    ApiResponse<RagAnswer> query(@RequestBody RagQuery request) {
        int topK = request.topK() <= 0 ? 5 : Math.min(request.topK(), 12);
        RetrieveRequest retrieveRequest = new RetrieveRequest(null, "default", null, request.question(), request.question(), 20, 20, topK);
        List<ChunkHit> hits = knowledgeBase.retrieve(retrieveRequest);
        ResumeAnswerIntent intent = ResumeAnswerIntent.detect(request.question());
        List<KnowledgeChunk> sources = intent == ResumeAnswerIntent.GENERIC_KB_ANSWER
                ? hits.stream().map(ChunkHit::toKnowledgeChunk).toList()
                : knowledgeBase.allChunks();
        String answer = hits.isEmpty() && intent == ResumeAnswerIntent.GENERIC_KB_ANSWER
                ? "根据当前知识库资料，暂未查询到足够相关的信息。"
                : answerGenerator.generate(request.question(), sources);
        GroundingCheckResult grounding = new GroundingChecker().check(new GroundingCheckRequest(request.question(), answer, sources));
        if (!"PASS".equals(grounding.result())) {
            answer = "根据当前知识库资料，暂未查询到相关信息。";
            sources = List.of();
        }
        return ApiResponse.success(new RagAnswer(answer, sources));
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ApiResponse<Void> badRequest(IllegalArgumentException exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ApiResponse<Void> uploadTooLarge(MaxUploadSizeExceededException exception) {
        return ApiResponse.failure("文件过大，请上传 50MB 以内的 PDF、DOCX、TXT 或 Markdown 文件。");
    }

    @ExceptionHandler(IOException.class)
    ApiResponse<Void> parseFailure(IOException exception) {
        return ApiResponse.failure("文件解析失败，请确认文件未加密、未损坏，并且包含可提取文本。");
    }
}

@RestController
@RequestMapping("/api/answer")
class AnswerGroundingController {
    @PostMapping("/grounding-check")
    ApiResponse<GroundingCheckResult> check(@RequestBody GroundingCheckRequest request) {
        return ApiResponse.success(new GroundingChecker().check(request));
    }
}

class RagRuntime {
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

    KnowledgeBase knowledgeBase() {
        return knowledgeBase;
    }

    String answerMode() {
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

@Component
class RagRedisCache {
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentRedisProperties properties;
    private final AgentRedisKeys keys;

    RagRedisCache(ObjectProvider<StringRedisTemplate> redisTemplate, ObjectMapper objectMapper, AgentRedisProperties properties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.keys = new AgentRedisKeys(properties.getEnv());
    }

    Optional<Vector> getEmbedding(String model, String text) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(keys.embedding(model, text));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new Vector(objectMapper.readValue(value, double[].class)));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    void putEmbedding(String model, String text, Vector vector) {
        if (!enabled() || vector == null) {
            return;
        }
        putJson(keys.embedding(model, text), vector.values(), properties.getRag().getEmbeddingCacheTtlSeconds());
    }

    Optional<List<ChunkHit>> getRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
        if (!enabled()) {
            return Optional.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK));
            if (value == null || value.isBlank()) {
                return Optional.empty();
            }
            List<Map<String, Object>> rows = objectMapper.readValue(value, new TypeReference<>() {});
            return Optional.of(rows.stream().map(this::chunkHit).toList());
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    void putRetrieve(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK, List<ChunkHit> hits) {
        if (!enabled()) {
            return;
        }
        putJson(retrieveKey(kbId, query, vectorTopN, keywordTopN, finalTopK), hits == null ? List.of() : hits, properties.getRag().getResultCacheTtlSeconds());
    }

    void incrementKbVersion(String kbId) {
        if (!enabled()) {
            return;
        }
        try {
            String key = keys.kbVersion(kbId);
            redisTemplate.opsForValue().increment(key);
            Duration ttl = AgentRedisTtl.ttl(properties.getVersion().getKeyTtlSeconds(), properties.getTtlJitterRatio());
            if (!ttl.isZero()) {
                redisTemplate.expire(key, ttl);
            }
        } catch (Exception ignored) {
        }
    }

    private String retrieveKey(String kbId, String query, int vectorTopN, int keywordTopN, int finalTopK) {
        long version = kbVersion(kbId);
        String hash = keys.hash(String.join("|", query == null ? "" : query, String.valueOf(vectorTopN), String.valueOf(keywordTopN), String.valueOf(finalTopK), envOrDefault("RAG_EMBEDDING_MODEL", envOrDefault("BGE_MODEL", "local"))));
        return keys.ragResult(kbId, version, hash);
    }

    private long kbVersion(String kbId) {
        try {
            String key = keys.kbVersion(kbId);
            String value = redisTemplate.opsForValue().get(key);
            if (value == null || value.isBlank()) {
                redisTemplate.opsForValue().setIfAbsent(key, "1");
                return 1;
            }
            return Long.parseLong(value);
        } catch (Exception ignored) {
            return 1;
        }
    }

    private void putJson(String key, Object value, long ttlSeconds) {
        try {
            String json = objectMapper.writeValueAsString(value);
            if (json.getBytes(StandardCharsets.UTF_8).length > properties.getMaxValueBytes()) {
                return;
            }
            Duration ttl = AgentRedisTtl.ttl(ttlSeconds, properties.getTtlJitterRatio());
            if (ttl.isZero()) {
                redisTemplate.opsForValue().set(key, json);
            } else {
                redisTemplate.opsForValue().set(key, json, ttl);
            }
        } catch (Exception ignored) {
        }
    }

    private ChunkHit chunkHit(Map<String, Object> row) {
        return new ChunkHit(
                stringValue(row.get("chunkId")),
                stringValue(row.get("docId")),
                stringValue(row.get("kbId")),
                stringValue(row.get("content")),
                stringValue(row.get("source")),
                stringValue(row.get("section")),
                intValue(row.get("page")),
                intValue(row.get("chunkIndex")),
                doubleValue(row.get("vectorScore")),
                doubleValue(row.get("keywordScore")),
                doubleValue(row.get("rerankScore"))
        );
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private double doubleValue(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private boolean enabled() {
        return properties.isEnabled() && redisTemplate != null;
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}

class CachedEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel delegate;
    private final RagRedisCache cache;
    private final String modelName;

    CachedEmbeddingModel(EmbeddingModel delegate, RagRedisCache cache, String modelName) {
        this.delegate = delegate;
        this.cache = cache;
        this.modelName = modelName == null || modelName.isBlank() ? "local" : modelName;
    }

    @Override
    public Vector embed(String text) {
        Optional<Vector> cached = cache.getEmbedding(modelName, text);
        if (cached.isPresent()) {
            return cached.get();
        }
        Vector vector = delegate.embed(text);
        cache.putEmbedding(modelName, text, vector);
        return vector;
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }
}

class KnowledgeBase {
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

    KnowledgeBase(Chunker chunker, EmbeddingModel embeddingModel, VectorStore vectorStore, DocumentCatalog documentCatalog, ChunkCatalog chunkCatalog, EvalCatalog evalCatalog, int chunkSize, int chunkOverlap, double denseWeight, double bm25Weight, double minScore, RagRedisCache redisCache) {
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

    DocumentIngestResult ingest(DocumentSource source) {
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

    List<ChunkHit> retrieve(RetrieveRequest request) {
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

    List<ChunkHit> rerank(String query, List<ChunkHit> inputChunks, int finalTopK) {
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

    RagEvaluationResult evaluate(RagEvaluationRequest request) {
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

    RagEvalDataset createDataset(RagEvalDatasetCreateRequest request) {
        return evalCatalog.createDataset(blankToDefault(request.kbId(), "default"), blankToDefault(request.name(), "未命名评测集"), blankToDefault(request.description(), ""), request.questions());
    }

    List<RagEvalDataset> datasets() {
        return evalCatalog.datasets();
    }

    List<RagEvalQuestion> datasetQuestions(String datasetId) {
        return evalCatalog.questions(datasetId);
    }

    List<KnowledgeChunk> search(String question, int topK) {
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

    List<DocumentSummary> documents() {
        return documents.values().stream()
                .sorted(Comparator.comparing(DocumentSummary::createTime).reversed())
                .toList();
    }

    List<KnowledgeChunk> allChunks() {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return chunks.values().stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList();
    }

    DocumentDeleteResult delete(String documentId) {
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

class DocumentParser {
    DocumentSource parse(MultipartFile file) throws IOException {
        String filename = Optional.ofNullable(file.getOriginalFilename()).filter(name -> !name.isBlank()).orElse("upload.txt");
        String contentType = Optional.ofNullable(file.getContentType()).orElse("application/octet-stream");
        byte[] bytes = file.getBytes();
        String text = extractText(filename, contentType, bytes);
        return new DocumentSource(UUID.randomUUID().toString(), filename, contentType, text, Instant.now());
    }

    private String extractText(String filename, String contentType, byte[] bytes) throws IOException {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf") || contentType.equalsIgnoreCase("application/pdf")) {
            return extractPdf(bytes);
        }
        if (lower.endsWith(".docx") || contentType.contains("wordprocessingml")) {
            return extractDocx(bytes);
        }
        if (lower.endsWith(".txt") || lower.endsWith(".md") || contentType.startsWith("text/")) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        throw new IllegalArgumentException("仅支持 PDF、DOCX、TXT、Markdown 文件。当前文件：" + filename);
    }

    private String extractPdf(byte[] bytes) throws IOException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            String text = new PDFTextStripper().getText(document);
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("PDF 未提取到文本。当前仅支持可复制文本的 PDF，扫描件需要先做 OCR。");
            }
            return text;
        }
    }

    private String extractDocx(byte[] bytes) throws IOException {
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            return document.getParagraphs().stream()
                    .map(XWPFParagraph::getText)
                    .filter(text -> text != null && !text.isBlank())
                    .reduce((left, right) -> left + "\n" + right)
                    .orElse("");
        }
    }
}


class DocumentCatalog {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Path path;
    private final RagMysql mysql;

    private DocumentCatalog(Path path, RagMysql mysql) {
        this.path = path;
        this.mysql = mysql;
    }

    static DocumentCatalog fromEnv(RagMapper ragMapper) {
        String value = Optional.ofNullable(System.getenv("RAG_METADATA_PATH")).orElse("/data/rag/documents.json").trim();
        return new DocumentCatalog(Path.of(value.isBlank() ? "/data/rag/documents.json" : value), RagMysql.fromEnv(ragMapper));
    }

    List<DocumentSummary> load() {
        if (mysql.enabled()) {
            return mysql.loadDocuments();
        }
        if (!Files.exists(path)) {
            return List.of();
        }
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(Files.readString(path, StandardCharsets.UTF_8), new TypeReference<>() {});
            List<DocumentSummary> result = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String documentId = stringValue(row.get("documentId"));
                String name = stringValue(row.get("name"));
                if (documentId.isBlank() || name.isBlank()) {
                    continue;
                }
                String contentType = stringValue(row.get("contentType"));
                int chunkCount = intValue(row.get("chunkCount"));
                Instant createTime = instantValue(row.get("createTime"));
                result.add(new DocumentSummary(documentId, name, contentType.isBlank() ? "application/octet-stream" : contentType, chunkCount, createTime));
            }
            return result;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    void save(List<DocumentSummary> documents) {
        if (mysql.enabled()) {
            mysql.replaceDocuments(documents);
            return;
        }
        try {
            Files.createDirectories(path.getParent());
            List<Map<String, Object>> rows = documents.stream()
                    .map(summary -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("documentId", summary.documentId());
                        row.put("name", summary.name());
                        row.put("contentType", summary.contentType());
                        row.put("chunkCount", summary.chunkCount());
                        row.put("createTime", summary.createTime().toString());
                        return row;
                    })
                    .toList();
            Files.writeString(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(rows), StandardCharsets.UTF_8);
        } catch (Exception exception) {
            throw new IllegalStateException("知识库元数据保存失败：" + exception.getMessage(), exception);
        }
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private Instant instantValue(Object value) {
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return Instant.now();
        }
    }
}

class ChunkCatalog {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Path path;
    private final RagMysql mysql;

    private ChunkCatalog(Path path, RagMysql mysql) {
        this.path = path;
        this.mysql = mysql;
    }

    static ChunkCatalog fromEnv(RagMapper ragMapper) {
        String value = Optional.ofNullable(System.getenv("RAG_CHUNKS_PATH")).orElse("/data/rag/chunks.json").trim();
        return new ChunkCatalog(Path.of(value.isBlank() ? "/data/rag/chunks.json" : value), RagMysql.fromEnv(ragMapper));
    }

    List<KnowledgeChunk> load() {
        if (mysql.enabled()) {
            return mysql.loadChunks();
        }
        if (!Files.exists(path)) {
            return List.of();
        }
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(Files.readString(path, StandardCharsets.UTF_8), new TypeReference<>() {});
            List<KnowledgeChunk> result = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String id = stringValue(row.get("id"));
                String documentId = stringValue(row.get("documentId"));
                String source = stringValue(row.get("source"));
                String content = stringValue(row.get("content"));
                if (id.isBlank() || documentId.isBlank() || content.isBlank()) {
                    continue;
                }
                result.add(new KnowledgeChunk(
                        id,
                        documentId,
                        stringValue(row.get("kbId")).isBlank() ? "default" : stringValue(row.get("kbId")),
                        source,
                        stringValue(row.get("title")),
                        stringValue(row.get("section")),
                        intValue(row.get("page")),
                        intValue(row.get("chunkIndex")),
                        content,
                        stringList(row.get("tags")),
                        intValue(row.get("tokenCount")),
                        Map.of(),
                        stringValue(row.get("vectorId")),
                        stringValue(row.get("sparseVectorId")),
                        0
                ));
            }
            return result;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    void save(List<KnowledgeChunk> chunks) {
        if (mysql.enabled()) {
            mysql.replaceChunks(chunks);
            return;
        }
        try {
            Files.createDirectories(path.getParent());
            List<Map<String, Object>> rows = chunks.stream()
                    .map(chunk -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", chunk.id());
                        row.put("documentId", chunk.documentId());
                        row.put("kbId", chunk.kbId());
                        row.put("source", chunk.source());
                        row.put("title", chunk.title());
                        row.put("section", chunk.section());
                        row.put("page", chunk.page());
                        row.put("chunkIndex", chunk.chunkIndex());
                        row.put("content", chunk.content());
                        row.put("tags", chunk.tags());
                        row.put("tokenCount", chunk.tokenCount());
                        row.put("metadata", chunk.metadata());
                        row.put("vectorId", chunk.vectorId());
                        row.put("sparseVectorId", chunk.sparseVectorId());
                        return row;
                    })
                    .toList();
            Files.writeString(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(rows), StandardCharsets.UTF_8);
        } catch (Exception exception) {
            throw new IllegalStateException("知识库切片元数据保存失败：" + exception.getMessage(), exception);
        }
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        if (value instanceof String text && !text.isBlank()) {
            return Arrays.stream(text.split(",")).map(String::trim).filter(item -> !item.isBlank()).toList();
        }
        return List.of();
    }
}

class EvalCatalog {
    private final RagMysql mysql;

    private EvalCatalog(RagMysql mysql) {
        this.mysql = mysql;
    }

    static EvalCatalog fromEnv(RagMapper ragMapper) {
        return new EvalCatalog(RagMysql.fromEnv(ragMapper));
    }

    RagEvalDataset createDataset(String kbId, String name, String description, List<RagEvalQuestion> questions) {
        if (!mysql.enabled()) {
            return new RagEvalDataset(UUID.randomUUID().toString(), kbId, name, description, Instant.now(), questions == null ? 0 : questions.size());
        }
        return mysql.createDataset(kbId, name, description, questions == null ? List.of() : questions);
    }

    List<RagEvalDataset> datasets() {
        return mysql.enabled() ? mysql.datasets() : List.of();
    }

    List<RagEvalQuestion> questions(String datasetId) {
        return mysql.enabled() ? mysql.questions(datasetId) : List.of();
    }
}

class RagMysql {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final boolean enabled;
    private final RagMapper mapper;

    private RagMysql(boolean enabled, RagMapper mapper) {
        this.enabled = enabled;
        this.mapper = mapper;
        if (enabled) {
            initSchema();
        }
    }

    static RagMysql fromEnv(RagMapper mapper) {
        String storage = Optional.ofNullable(System.getenv("RAG_STORAGE")).orElse("json").trim();
        boolean enabled = "mysql".equalsIgnoreCase(storage) && mapper != null;
        return new RagMysql(enabled, mapper);
    }

    boolean enabled() {
        return enabled;
    }

    List<DocumentSummary> loadDocuments() {
        try {
            return mapper.loadDocuments().stream()
                    .map(row -> new DocumentSummary(
                            stringColumn(row, "document_id"),
                            stringColumn(row, "name"),
                            stringColumn(row, "content_type"),
                            intColumn(row, "chunk_count"),
                            instantColumn(row, "create_time")
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 MySQL 知识库文档失败：" + exception.getMessage(), exception);
        }
    }

    void replaceDocuments(List<DocumentSummary> documents) {
        try {
            mapper.deleteDocuments();
            List<RagDocumentRow> rows = documents.stream()
                    .map(document -> new RagDocumentRow(document.documentId(), document.name(), document.contentType(), document.chunkCount(), Timestamp.from(document.createTime())))
                    .toList();
            if (!rows.isEmpty()) {
                mapper.insertDocuments(rows);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("保存 MySQL 知识库文档失败：" + exception.getMessage(), exception);
        }
    }

    List<KnowledgeChunk> loadChunks() {
        try {
            return mapper.loadChunks().stream()
                    .map(row -> new KnowledgeChunk(
                            stringColumn(row, "id"),
                            stringColumn(row, "doc_id"),
                            stringColumn(row, "kb_id"),
                            stringColumn(row, "source"),
                            stringColumn(row, "title"),
                            stringColumn(row, "section"),
                            intColumn(row, "page"),
                            intColumn(row, "chunk_index"),
                            stringColumn(row, "content"),
                            readStringList(stringColumn(row, "tags")),
                            intColumn(row, "token_count"),
                            readMap(stringColumn(row, "metadata")),
                            stringColumn(row, "vector_id"),
                            stringColumn(row, "sparse_vector_id"),
                            0
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 MySQL 知识库切片失败：" + exception.getMessage(), exception);
        }
    }

    void replaceChunks(List<KnowledgeChunk> chunks) {
        try {
            mapper.deleteChunks();
            Timestamp now = Timestamp.from(Instant.now());
            List<RagChunkRow> rows = chunks.stream()
                    .map(chunk -> new RagChunkRow(
                            chunk.id(),
                            chunk.kbId(),
                            chunk.documentId(),
                            chunk.chunkIndex(),
                            chunk.title(),
                            chunk.section(),
                            chunk.page(),
                            chunk.content(),
                            "",
                            writeJson(chunk.metadata()),
                            chunk.vectorId(),
                            chunk.sparseVectorId(),
                            chunk.tokenCount(),
                            chunk.source(),
                            writeJson(chunk.tags()),
                            now
                    ))
                    .toList();
            if (!rows.isEmpty()) {
                mapper.insertChunks(rows);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("保存 MySQL 知识库切片失败：" + exception.getMessage(), exception);
        }
    }

    RagEvalDataset createDataset(String kbId, String name, String description, List<RagEvalQuestion> questions) {
        String datasetId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        try {
            mapper.insertDataset(new RagEvalDatasetRow(datasetId, kbId, name, description, Timestamp.from(now)));
            List<RagEvalQuestionRow> rows = questions.stream()
                    .map(question -> new RagEvalQuestionRow(
                            UUID.randomUUID().toString(),
                            datasetId,
                            question.question(),
                            "",
                            writeJson(question.expectedChunkIds() == null ? List.of() : question.expectedChunkIds()),
                            writeJson(question.answerKeywords() == null ? List.of() : question.answerKeywords()),
                            Timestamp.from(now)
                    ))
                    .toList();
            if (!rows.isEmpty()) {
                mapper.insertQuestions(rows);
            }
            return new RagEvalDataset(datasetId, kbId, name, description, now, questions.size());
        } catch (Exception exception) {
            throw new IllegalStateException("创建 RAG 评测集失败：" + exception.getMessage(), exception);
        }
    }

    List<RagEvalDataset> datasets() {
        try {
            return mapper.datasets().stream()
                    .map(row -> new RagEvalDataset(
                            stringColumn(row, "id"),
                            stringColumn(row, "kb_id"),
                            stringColumn(row, "name"),
                            stringColumn(row, "description"),
                            instantColumn(row, "create_time"),
                            intColumn(row, "question_count")
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测集失败：" + exception.getMessage(), exception);
        }
    }

    List<RagEvalQuestion> questions(String datasetId) {
        try {
            return mapper.questions(datasetId).stream()
                    .map(row -> new RagEvalQuestion(
                            stringColumn(row, "question"),
                            readStringList(stringColumn(row, "expected_chunk_ids")),
                            readStringList(stringColumn(row, "answer_keywords"))
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测问题失败：" + exception.getMessage(), exception);
        }
    }

    private void initSchema() {
        try {
            mapper.createDocumentTable();
            mapper.createChunkTable();
            mapper.createEvalDatasetTable();
            mapper.createEvalQuestionTable();
            addChunkColumnIfMissing("page", "INT DEFAULT 0");
            addChunkColumnIfMissing("source", "VARCHAR(512)");
            addChunkColumnIfMissing("tags", "JSON");
        } catch (Exception exception) {
            throw new IllegalStateException("初始化 MySQL RAG 表失败：" + exception.getMessage(), exception);
        }
    }

    private void addChunkColumnIfMissing(String column, String definition) {
        try {
            mapper.addChunkColumnIfMissing(column, definition);
        } catch (Exception ignored) {
            // Column already exists.
        }
    }

    private String writeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            Object value = OBJECT_MAPPER.readValue(json, Object.class);
            if (value instanceof List<?> list) {
                return list.stream().map(String::valueOf).toList();
            }
        } catch (Exception ignored) {
            return Arrays.stream(json.split(",")).map(String::trim).filter(item -> !item.isBlank()).toList();
        }
        return List.of();
    }

    private String stringColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        return value == null ? "" : String.valueOf(value);
    }

    private int intColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private Instant instantColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return Instant.now();
        }
    }

    private Object columnValue(Map<String, Object> row, String column) {
        if (row.containsKey(column)) {
            return row.get(column);
        }
        String camelCase = toCamelCase(column);
        if (row.containsKey(camelCase)) {
            return row.get(camelCase);
        }
        String upperCase = column.toUpperCase(Locale.ROOT);
        if (row.containsKey(upperCase)) {
            return row.get(upperCase);
        }
        return null;
    }

    private String toCamelCase(String value) {
        StringBuilder result = new StringBuilder();
        boolean upperNext = false;
        for (char ch : value.toCharArray()) {
            if (ch == '_') {
                upperNext = true;
            } else if (upperNext) {
                result.append(Character.toUpperCase(ch));
                upperNext = false;
            } else {
                result.append(ch);
            }
        }
        return result.toString();
    }
}

class Chunker {
    List<ChunkDraft> split(DocumentSource source, int targetTokens, int overlapTokens) {
        if (source.content() == null || source.content().isBlank()) {
            return List.of();
        }
        List<ChunkDraft> structured = structuredSplit(source, targetTokens, overlapTokens);
        if (!structured.isEmpty()) {
            return structured;
        }
        return splitText(source.content(), source.name(), "正文", targetTokens, overlapTokens).stream()
                .map(text -> draft(source.name(), "正文", text, List.of("generic"), Map.of("strategy", "window")))
                .toList();
    }

    List<String> split(String content, int targetTokens, int overlapTokens) {
        return splitText(content, "", "正文", targetTokens, overlapTokens);
    }

    private List<ChunkDraft> structuredSplit(DocumentSource source, int targetTokens, int overlapTokens) {
        List<SectionBlock> sections = sections(source.content());
        if (sections.size() <= 1 && "正文".equals(sections.get(0).section())) {
            return List.of();
        }
        List<ChunkDraft> result = new ArrayList<>();
        for (SectionBlock section : sections) {
            if (section.content().isBlank()) {
                continue;
            }
            if (isResumeItemSection(section.section())) {
                List<String> items = resumeItems(section.content());
                if (!items.isEmpty()) {
                    for (String item : items) {
                        result.add(draft(source.name(), section.section(), item, tagsFor(section.section()), Map.of("strategy", "resume-section")));
                    }
                    continue;
                }
            }
            for (String text : splitText(section.content(), source.name(), section.section(), targetTokens, overlapTokens)) {
                result.add(draft(source.name(), section.section(), text, tagsFor(section.section()), Map.of("strategy", "section-window")));
            }
        }
        return result;
    }

    private List<SectionBlock> sections(String content) {
        List<SectionBlock> result = new ArrayList<>();
        String currentSection = "正文";
        StringBuilder current = new StringBuilder();
        for (String rawLine : content.replace('\r', '\n').split("\\R+")) {
            String line = rawLine.trim();
            if (line.isBlank()) {
                continue;
            }
            if (isHeading(line)) {
                if (!current.toString().isBlank()) {
                    result.add(new SectionBlock(currentSection, current.toString().trim()));
                    current = new StringBuilder();
                }
                currentSection = normalizeHeading(line);
            } else {
                current.append(line).append('\n');
            }
        }
        if (!current.toString().isBlank()) {
            result.add(new SectionBlock(currentSection, current.toString().trim()));
        }
        return result.isEmpty() ? List.of(new SectionBlock("正文", content)) : result;
    }

    private List<String> resumeItems(String content) {
        List<String> items = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Pattern dateRange = Pattern.compile("\\d{4}\\.\\d{2}\\s*-\\s*\\d{4}\\.\\d{2}");
        for (String rawLine : content.split("\\R+")) {
            String line = rawLine.trim();
            if (line.isBlank()) {
                continue;
            }
            boolean startsItem = dateRange.matcher(line).find();
            if (startsItem && !current.toString().isBlank()) {
                items.add(current.toString().trim());
                current = new StringBuilder();
            }
            current.append(line).append('\n');
        }
        if (!current.toString().isBlank()) {
            items.add(current.toString().trim());
        }
        return items.stream().filter(item -> estimateTokens(item) >= 4).toList();
    }

    private List<String> splitText(String content, String title, String section, int targetTokens, int overlapTokens) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        List<String> sentences = sentences(content.replace('\r', '\n'));
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentTokens = 0;
        for (String sentence : sentences) {
            int tokens = estimateTokens(sentence);
            if (currentTokens > 0 && currentTokens + tokens > targetTokens) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(tailOverlap(current.toString(), overlapTokens));
                currentTokens = estimateTokens(current.toString());
            }
            current.append(sentence).append('\n');
            currentTokens += tokens;
        }
        if (!current.toString().isBlank()) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    private ChunkDraft draft(String title, String section, String content, List<String> tags, Map<String, Object> metadata) {
        return new ChunkDraft(title, section, 0, content, tags, estimateTokens(content), metadata);
    }

    private boolean isHeading(String line) {
        String value = line == null ? "" : line.trim();
        if (value.isBlank() || value.length() > 24 || Pattern.compile("\\d{4}\\.\\d{2}").matcher(value).find()) {
            return false;
        }
        if (value.matches("^#{1,6}\\s+.+") || value.matches("^[一二三四五六七八九十]+[、.]\\s*.+")) {
            return true;
        }
        String normalized = normalizeHeading(value);
        return Set.of("个人信息", "联系方式", "教育经历", "专业技能", "技能", "工作经历", "项目经历", "实习经历", "证书", "正文").contains(normalized);
    }

    private String normalizeHeading(String line) {
        String value = line.replaceAll("^#{1,6}\\s+", "").replaceAll("^[一二三四五六七八九十]+[、.]\\s*", "").replaceAll("[:：]$", "").trim();
        if (value.matches("^(联系|联系方式|电话|邮箱)$")) return "联系方式";
        if (value.matches("^(项目|项目经历|项目经验)$")) return "项目经历";
        if (value.matches("^(工作|工作经历|工作经验|实习经历)$")) return value.contains("实习") ? "实习经历" : "工作经历";
        if (value.matches("^(专业技能|技能|技术能力)$")) return "专业技能";
        if (value.matches("^(教育|教育经历|教育背景)$")) return "教育经历";
        if (value.matches("^(个人|个人信息|基本信息)$")) return "个人信息";
        return value;
    }

    private boolean isResumeItemSection(String section) {
        return Set.of("项目经历", "工作经历", "实习经历").contains(section);
    }

    private List<String> tagsFor(String section) {
        return switch (section) {
            case "项目经历" -> List.of("resume", "project");
            case "工作经历", "实习经历" -> List.of("resume", "work");
            case "专业技能" -> List.of("resume", "skill");
            case "联系方式", "个人信息" -> List.of("resume", "contact");
            default -> List.of("knowledge");
        };
    }

    private List<String> sentences(String content) {
        BreakIterator iterator = BreakIterator.getSentenceInstance(Locale.CHINA);
        iterator.setText(content);
        List<String> result = new ArrayList<>();
        int start = iterator.first();
        for (int end = iterator.next(); end != BreakIterator.DONE; start = end, end = iterator.next()) {
            String sentence = content.substring(start, end).trim();
            if (!sentence.isBlank()) {
                result.add(sentence);
            }
        }
        if (result.isEmpty()) {
            Arrays.stream(content.split("\\R+"))
                    .map(String::trim)
                    .filter(line -> !line.isBlank())
                    .forEach(result::add);
        }
        return result;
    }

    private String tailOverlap(String text, int overlapTokens) {
        List<String> tokens = Tokenizer.tokens(text);
        if (tokens.isEmpty()) {
            return "";
        }
        int from = Math.max(0, tokens.size() - overlapTokens);
        return String.join("", tokens.subList(from, tokens.size())) + "\n";
    }

    private int estimateTokens(String text) {
        return Math.max(1, Tokenizer.tokens(text).size());
    }
}

record ChunkDraft(String title, String section, int page, String content, List<String> tags, int tokenCount, Map<String, Object> metadata) {
}

record SectionBlock(String section, String content) {
}

interface EmbeddingModel {
    Vector embed(String text);

    int dimensions();
}

class LocalEmbeddingModel implements EmbeddingModel {
    private static final int DIMENSIONS = 384;

    @Override
    public Vector embed(String text) {
        double[] vector = new double[DIMENSIONS];
        for (String token : Tokenizer.tokens(text)) {
            int hash = token.hashCode();
            int index = Math.floorMod(hash, DIMENSIONS);
            vector[index] += hash >= 0 ? 1.0 : -1.0;
        }
        return new Vector(vector);
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }
}

class BgeEmbeddingModel implements EmbeddingModel {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String baseUrl = envOrDefault("BGE_BASE_URL", "");
    private final String apiKey = envOrDefault("BGE_API_KEY", "");
    private final String model = envOrDefault("BGE_MODEL", "BAAI/bge-m3");
    private final int dimensions = Integer.parseInt(envOrDefault("BGE_DIMENSIONS", "1024"));

    @Override
    public Vector embed(String text) {
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("BGE_BASE_URL 未配置");
        }
        Map<String, Object> body = Map.of("model", model, "input", text == null ? "" : text);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/embeddings"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (!apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE embedding 请求失败：HTTP " + response.statusCode());
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object data = payload.get("data");
            if (data instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
                Object embedding = first.get("embedding");
                if (embedding instanceof List<?> values) {
                    double[] vector = new double[values.size()];
                    for (int i = 0; i < values.size(); i++) {
                        vector[i] = ((Number) values.get(i)).doubleValue();
                    }
                    return new Vector(vector);
                }
            }
            throw new IllegalStateException("BGE embedding 响应格式不正确");
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    private String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}

class FallbackEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel primary;
    private final EmbeddingModel fallback;

    FallbackEmbeddingModel(EmbeddingModel primary, EmbeddingModel fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public Vector embed(String text) {
        try {
            return primary.embed(text);
        } catch (Exception ignored) {
            return fallback.embed(text);
        }
    }

    @Override
    public int dimensions() {
        return primary.dimensions();
    }
}

interface VectorStore {
    void add(KnowledgeChunk chunk, Vector embedding);

    List<KnowledgeChunk> search(String question, Vector queryVector, int topK);

    void deleteByDocumentId(String documentId);
}

class InMemoryVectorStore implements VectorStore {
    private final Map<String, IndexedChunk> chunks = new ConcurrentHashMap<>();
    private final SimpleReranker reranker;

    InMemoryVectorStore(SimpleReranker reranker) {
        this.reranker = reranker;
    }

    @Override
    public void add(KnowledgeChunk chunk, Vector embedding) {
        chunks.put(chunk.id(), new IndexedChunk(chunk, embedding));
    }

    @Override
    public List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        List<ScoredChunk> vectorHits = chunks.values().stream()
                .map(indexed -> new ScoredChunk(indexed.chunk(), cosine(queryVector.values(), indexed.embedding().values())))
                .filter(hit -> hit.score() > 0.0)
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .limit(Math.max(topK * 3L, topK))
                .toList();
        return reranker.rerank(question, vectorHits).stream()
                .limit(topK)
                .map(hit -> hit.chunk().withScore(hit.score()))
                .toList();
    }

    @Override
    public void deleteByDocumentId(String documentId) {
        chunks.entrySet().removeIf(entry -> entry.getValue().chunk().documentId().equals(documentId));
    }

    private double cosine(double[] left, double[] right) {
        if (left.length != right.length) {
            return 0;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        if (leftNorm == 0 || rightNorm == 0) {
            return 0;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }
}

class FallbackVectorStore implements VectorStore {
    private final VectorStore primary;
    private final VectorStore fallback;

    FallbackVectorStore(VectorStore primary, VectorStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public void add(KnowledgeChunk chunk, Vector embedding) {
        fallback.add(chunk, embedding);
        try {
            primary.add(chunk, embedding);
        } catch (Exception ignored) {
            // Milvus 未就绪时保持本地索引可用。
        }
    }

    @Override
    public List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        List<KnowledgeChunk> fallbackHits = fallback.search(question, queryVector, topK);
        if (!fallbackHits.isEmpty()) {
            return fallbackHits;
        }
        try {
            return primary.search(question, queryVector, topK);
        } catch (Exception ignored) {
            // Milvus 查询失败时回退本地索引。
            return List.of();
        }
    }

    @Override
    public void deleteByDocumentId(String documentId) {
        try {
            primary.deleteByDocumentId(documentId);
        } finally {
            fallback.deleteByDocumentId(documentId);
        }
    }
}

class MilvusVectorStore implements VectorStore {
    private static final String ID = "id";
    private static final String VECTOR = "embedding";
    private static final String DOCUMENT_ID = "document_id";
    private static final String SOURCE = "source";
    private static final String CHUNK_INDEX = "chunk_index";
    private static final String CONTENT = "content";

    private final Gson gson = new Gson();
    private final int dimensions;
    private final String uri = envOrDefault("MILVUS_URI", "http://milvus:19530");
    private final String token = envOrDefault("MILVUS_TOKEN", "");
    private final String collection = envOrDefault("MILVUS_COLLECTION", "agent_knowledge_chunks");
    private MilvusClientV2 client;
    private boolean initialized;

    MilvusVectorStore(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public synchronized void add(KnowledgeChunk chunk, Vector embedding) {
        ensureReady();
        JsonObject row = new JsonObject();
        row.addProperty(ID, chunk.id());
        row.add(VECTOR, gson.toJsonTree(toFloatList(embedding.values())));
        row.addProperty(DOCUMENT_ID, chunk.documentId());
        row.addProperty(SOURCE, chunk.source());
        row.addProperty(CHUNK_INDEX, chunk.chunkIndex());
        row.addProperty(CONTENT, chunk.content());
        client.insert(InsertReq.builder().collectionName(collection).data(Collections.singletonList(row)).build());
    }

    @Override
    public synchronized List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
        ensureReady();
        SearchResp response = client.search(SearchReq.builder()
                .collectionName(collection)
                .data(Collections.singletonList(new FloatVec(toFloatArray(queryVector.values()))))
                .topK(topK)
                .outputFields(List.of(ID, DOCUMENT_ID, SOURCE, CHUNK_INDEX, CONTENT))
                .build());
        if (response.getSearchResults().isEmpty()) {
            return List.of();
        }
        return response.getSearchResults().get(0).stream()
                .map(result -> {
                    Map<String, Object> entity = result.getEntity();
                    return new KnowledgeChunk(
                            value(entity.get(ID), String.valueOf(result.getId())),
                            value(entity.get(DOCUMENT_ID), ""),
                            value(entity.get(SOURCE), "unknown"),
                            intValue(entity.get(CHUNK_INDEX)),
                            value(entity.get(CONTENT), ""),
                            result.getScore()
                    );
                })
                .toList();
    }

    @Override
    public synchronized void deleteByDocumentId(String documentId) {
        ensureReady();
        client.delete(DeleteReq.builder()
                .collectionName(collection)
                .filter(DOCUMENT_ID + " == \"" + escapeFilterValue(documentId) + "\"")
                .build());
    }

    private void ensureReady() {
        if (initialized) {
            return;
        }
        var builder = ConnectConfig.builder().uri(uri);
        if (!token.isBlank()) {
            builder.token(token);
        }
        client = new MilvusClientV2(builder.build());
        if (!client.hasCollection(HasCollectionReq.builder().collectionName(collection).build())) {
            CreateCollectionReq.CollectionSchema schema = client.createSchema();
            schema.addField(AddFieldReq.builder().fieldName(ID).dataType(DataType.VarChar).isPrimaryKey(Boolean.TRUE).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(VECTOR).dataType(DataType.FloatVector).dimension(dimensions).build());
            schema.addField(AddFieldReq.builder().fieldName(DOCUMENT_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(SOURCE).dataType(DataType.VarChar).maxLength(512).build());
            schema.addField(AddFieldReq.builder().fieldName(CHUNK_INDEX).dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName(CONTENT).dataType(DataType.VarChar).maxLength(8192).build());
            IndexParam indexParam = IndexParam.builder()
                    .fieldName(VECTOR)
                    .metricType(IndexParam.MetricType.COSINE)
                    .build();
            client.createCollection(CreateCollectionReq.builder()
                    .collectionName(collection)
                    .collectionSchema(schema)
                    .indexParams(Collections.singletonList(indexParam))
                    .build());
        }
        client.loadCollection(LoadCollectionReq.builder().collectionName(collection).build());
        initialized = true;
    }

    private List<Float> toFloatList(double[] values) {
        List<Float> result = new ArrayList<>(values.length);
        for (double value : values) {
            result.add((float) value);
        }
        return result;
    }

    private float[] toFloatArray(double[] values) {
        float[] result = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (float) values[i];
        }
        return result;
    }

    private String value(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private int intValue(Object value) {
        return value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
    }

    private String escapeFilterValue(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}

class Bm25Index {
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Integer>> termFrequency = new ConcurrentHashMap<>();
    private final Map<String, Integer> documentFrequency = new ConcurrentHashMap<>();
    private double averageLength = 1.0;

    void rebuild(Collection<KnowledgeChunk> sourceChunks) {
        chunks.clear();
        termFrequency.clear();
        documentFrequency.clear();
        int totalLength = 0;
        for (KnowledgeChunk chunk : sourceChunks) {
            chunks.put(chunk.id(), chunk);
            Map<String, Integer> tf = frequencies(terms(chunk.content()));
            termFrequency.put(chunk.id(), tf);
            totalLength += tf.values().stream().mapToInt(Integer::intValue).sum();
            tf.keySet().forEach(term -> documentFrequency.merge(term, 1, Integer::sum));
        }
        averageLength = chunks.isEmpty() ? 1.0 : Math.max(1.0, (double) totalLength / chunks.size());
    }

    List<ScoredChunk> search(String query, int topK) {
        List<String> queryTerms = terms(query);
        if (queryTerms.isEmpty() || chunks.isEmpty()) {
            return List.of();
        }
        double max = 0;
        List<ScoredChunk> raw = new ArrayList<>();
        for (KnowledgeChunk chunk : chunks.values()) {
            double score = score(queryTerms, chunk.id());
            if (score > 0) {
                max = Math.max(max, score);
                raw.add(new ScoredChunk(chunk, score));
            }
        }
        double normalizer = max <= 0 ? 1 : max;
        return raw.stream()
                .map(hit -> new ScoredChunk(hit.chunk(), Math.min(1.0, hit.score() / normalizer)))
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .limit(topK)
                .toList();
    }

    private double score(List<String> queryTerms, String chunkId) {
        Map<String, Integer> tf = termFrequency.getOrDefault(chunkId, Map.of());
        int docLength = Math.max(1, tf.values().stream().mapToInt(Integer::intValue).sum());
        double score = 0;
        double k1 = 1.5;
        double b = 0.75;
        int totalDocs = Math.max(1, chunks.size());
        for (String term : queryTerms) {
            int frequency = tf.getOrDefault(term, 0);
            if (frequency == 0) {
                continue;
            }
            int df = documentFrequency.getOrDefault(term, 0);
            double idf = Math.log(1 + (totalDocs - df + 0.5) / (df + 0.5));
            double denominator = frequency + k1 * (1 - b + b * docLength / averageLength);
            score += idf * frequency * (k1 + 1) / denominator;
        }
        return score;
    }

    private Map<String, Integer> frequencies(List<String> terms) {
        Map<String, Integer> result = new HashMap<>();
        for (String term : terms) {
            result.merge(term, 1, Integer::sum);
        }
        return result;
    }

    private List<String> terms(String text) {
        List<String> result = new ArrayList<>(Tokenizer.tokens(text));
        result.addAll(KeywordTerms.extract(text));
        return result.stream().filter(term -> term.length() > 0).distinct().toList();
    }
}

class SimpleReranker {
    List<ScoredChunk> rerank(String question, List<ScoredChunk> candidates) {
        Set<String> queryTokens = new HashSet<>(Tokenizer.tokens(question));
        return candidates.stream()
                .map(candidate -> {
                    Set<String> chunkTokens = new HashSet<>(Tokenizer.tokens(candidate.chunk().content()));
                    chunkTokens.retainAll(queryTokens);
                    double lexicalBoost = queryTokens.isEmpty() ? 0 : (double) chunkTokens.size() / queryTokens.size();
                    double finalScore = candidate.score() * 0.75 + lexicalBoost * 0.25;
                    return new ScoredChunk(candidate.chunk(), finalScore);
                })
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .toList();
    }
}

class RagAnswerGenerator {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String deepSeekApiKey = env("DEEPSEEK_API_KEY");
    private final String deepSeekBaseUrl = envOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com");
    private final String deepSeekModel = envOrDefault("DEEPSEEK_MODEL", "deepseek-chat");
    private final String qwenApiKey = env("QWEN_API_KEY");
    private final String qwenBaseUrl = envOrDefault("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1");
    private final String qwenModel = envOrDefault("QWEN_MODEL", "qwen3.6-plus");
    private final String answerMode;

    RagAnswerGenerator(String answerMode) {
        this.answerMode = answerMode == null || answerMode.isBlank() ? "llm" : answerMode.trim();
    }

    String generate(String question, List<KnowledgeChunk> sources) {
        if (!"llm".equalsIgnoreCase(answerMode)) {
            return fallbackAnswer(question, sources);
        }
        String prompt = buildPrompt(question, sources);
        if (!deepSeekApiKey.isBlank()) {
            Optional<String> answer = callChatCompletion(deepSeekBaseUrl, deepSeekApiKey, deepSeekModel, prompt);
            if (answer.isPresent()) {
                return answer.get();
            }
        }
        if (!qwenApiKey.isBlank()) {
            Optional<String> answer = callChatCompletion(qwenBaseUrl, qwenApiKey, qwenModel, prompt);
            if (answer.isPresent()) {
                return answer.get();
            }
        }
        return fallbackAnswer(question, sources);
    }

    private String buildPrompt(String question, List<KnowledgeChunk> sources) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业知识库 RAG 助手。只能基于给定资料回答；如果资料不足，明确说明不足。回答必须包含引用来源，格式如 [source:chunkIndex]。\n\n");
        prompt.append("问题：").append(question).append("\n\n资料：\n");
        for (KnowledgeChunk source : sources) {
            prompt.append("[").append(source.source()).append(":").append(source.chunkIndex()).append("] ")
                    .append(source.content()).append("\n\n");
        }
        return prompt.toString();
    }

    private Optional<String> callChatCompletion(String baseUrl, String apiKey, String model, String prompt) {
        Map<String, Object> body = Map.of(
                "model", model,
                "stream", false,
                "messages", List.of(
                        Map.of("role", "system", "content", "你是严谨的企业知识库问答助手。"),
                        Map.of("role", "user", "content", prompt)
                )
        );
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object choices = payload.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
                Object message = first.get("message");
                if (message instanceof Map<?, ?> messageMap) {
                    Object content = messageMap.get("content");
                    if (content instanceof String text && !text.isBlank()) {
                        return Optional.of(text.trim());
                    }
                }
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private String fallbackAnswer(String question, List<KnowledgeChunk> sources) {
        if (sources == null || sources.isEmpty()) {
            return "根据当前知识库资料，暂未查询到相关信息。";
        }
        ResumeAnswerIntent intent = ResumeAnswerIntent.detect(question);
        Optional<String> deterministicAnswer = deterministicAnswer(intent, sources);
        if (deterministicAnswer.isPresent()) {
            return deterministicAnswer.get();
        }
        List<AnswerSnippet> snippets = selectAnswerSnippets(question, intent, sources);
        if (snippets.isEmpty()) {
            return "根据当前知识库资料，暂未查询到足够相关的信息。";
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料：\n");
        int index = 1;
        for (AnswerSnippet snippet : snippets) {
            answer.append(index++).append(". ").append(trim(snippet.text(), 180)).append("\n")
                    .append("来源：").append(snippet.source()).append(" #").append(snippet.chunkIndex()).append("\n");
        }
        return answer.toString();
    }

    private Optional<String> deterministicAnswer(ResumeAnswerIntent intent, List<KnowledgeChunk> sources) {
        ResumeStructure structure = ResumeStructureExtractor.extract(sources);
        return switch (intent) {
            case LATEST_PROJECT -> latestProjectAnswer(structure.projects());
            case LIST_PROJECTS -> projectListAnswer(structure.projects());
            case COUNT_PROJECTS -> projectCountAnswer(structure.projects());
            case COUNT_WORK_EXPERIENCE -> workExperienceCountAnswer(structure.workExperiences());
            default -> Optional.empty();
        };
    }

    private Optional<String> latestProjectAnswer(List<ResumeProject> projects) {
        return projects.stream()
                .max(Comparator.comparing(ResumeProject::end).thenComparing(ResumeProject::start))
                .map(project -> "根据当前知识库资料：\n1. 最新项目是 " + project.display() + "\n来源：" + project.source() + " #" + project.chunkIndex() + "\n");
    }

    private Optional<String> projectListAnswer(List<ResumeProject> projects) {
        if (projects.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料，共找到 ").append(projects.size()).append(" 个项目：\n");
        int index = 1;
        for (ResumeProject project : projects) {
            answer.append(index++).append(". ").append(project.display()).append("\n")
                    .append("来源：").append(project.source()).append(" #").append(project.chunkIndex()).append("\n");
        }
        return Optional.of(answer.toString());
    }

    private Optional<String> projectCountAnswer(List<ResumeProject> projects) {
        if (projects.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料，共找到 ").append(projects.size()).append(" 个项目。\n");
        int index = 1;
        for (ResumeProject project : projects) {
            answer.append(index++).append(". ").append(project.name()).append(" ").append(project.period()).append("\n")
                    .append("来源：").append(project.source()).append(" #").append(project.chunkIndex()).append("\n");
        }
        return Optional.of(answer.toString());
    }

    private Optional<String> workExperienceCountAnswer(List<WorkExperience> workExperiences) {
        if (workExperiences.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料，共找到 ").append(workExperiences.size()).append(" 段工作经历：\n");
        int index = 1;
        for (WorkExperience work : workExperiences) {
            answer.append(index++).append(". ").append(work.display()).append("\n")
                    .append("来源：").append(work.source()).append(" #").append(work.chunkIndex()).append("\n");
        }
        return Optional.of(answer.toString());
    }

    private List<AnswerSnippet> selectAnswerSnippets(String question, ResumeAnswerIntent intent, List<KnowledgeChunk> sources) {
        Set<String> terms = answerTerms(question);
        boolean contactQuestion = intent == ResumeAnswerIntent.CONTACT_INFO;
        boolean projectQuestion = intent.isProjectIntent();
        if (projectQuestion) {
            List<AnswerSnippet> projectSnippets = selectProjectSnippets(sources);
            if (!projectSnippets.isEmpty()) {
                return projectSnippets;
            }
        }
        return sources.stream()
                .flatMap(source -> splitEvidenceLines(source.content()).stream()
                        .map(line -> new AnswerSnippet(source.source(), source.chunkIndex(), cleanLine(line), scoreLine(line, terms, contactQuestion, projectQuestion))))
                .filter(snippet -> snippet.score() > 0 && !snippet.text().isBlank() && !isWeakHeading(snippet.text()))
                .sorted(Comparator.comparingDouble(AnswerSnippet::score).reversed())
                .limit(contactQuestion ? 2 : 4)
                .toList();
    }

    private List<AnswerSnippet> selectProjectSnippets(List<KnowledgeChunk> sources) {
        ResumeStructure structure = ResumeStructureExtractor.extract(sources);
        List<ResumeProject> projects = structure.projects();
        if (projects.isEmpty()) {
            return List.of();
        }
        List<AnswerSnippet> snippets = new ArrayList<>();
        for (ResumeProject project : projects) {
            snippets.add(new AnswerSnippet(project.source(), project.chunkIndex(), project.display(), 30 - snippets.size()));
            if (snippets.size() >= 5) {
                return snippets;
            }
        }
        return snippets;
    }

    private boolean looksLikeProjectTitle(String line, boolean afterProjectHeading) {
        if (line == null || line.isBlank() || isWeakHeading(line)) {
            return false;
        }
        boolean hasProjectDate = Pattern.compile("\\d{4}\\.\\d{2}\\s*-\\s*\\d{4}\\.\\d{2}").matcher(line).find();
        if (!hasProjectDate) {
            return false;
        }
        if (line.contains("大学") || line.contains("JAVA开发") || line.contains("公司")) {
            return false;
        }
        return afterProjectHeading || containsAny(line, "系统", "平台", "Market", "DaaS", "AI", "服务");
    }

    private boolean isWeakHeading(String line) {
        String value = line == null ? "" : line.trim();
        return Set.of("项目经历", "核心职责", "核心职责:", "专业技能", "工作经历", "教育经历", "技术栈", "技术栈:").contains(value);
    }

    private Set<String> answerTerms(String question) {
        Set<String> terms = new LinkedHashSet<>(KeywordTerms.extract(question));
        if (containsAny(question, "电话", "手机", "联系", "邮箱")) {
            terms.addAll(List.of("电话", "手机", "联系", "联系方式", "邮箱"));
        }
        if (containsAny(question, "项目", "经历", "做过")) {
            terms.addAll(List.of("项目经历", "项目", "技术栈", "核心职责", "工作经历"));
        }
        if (containsAny(question, "技术", "熟悉", "会哪些", "能力")) {
            terms.addAll(List.of("专业技能", "技术栈", "熟悉", "熟练", "掌握", "开发框架"));
        }
        if (containsAny(question, "后端", "开发经验")) {
            terms.addAll(List.of("JAVA开发", "后端开发", "SpringBoot", "Springcloud", "微服务"));
        }
        return terms;
    }

    private List<String> splitEvidenceLines(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String rawLine : content.split("\\R+")) {
            String line = rawLine.trim();
            if (line.isBlank()) {
                continue;
            }
            if (line.length() <= 220) {
                lines.add(line);
                continue;
            }
            Arrays.stream(line.split("(?<=[。；;])"))
                    .map(String::trim)
                    .filter(part -> !part.isBlank())
                    .forEach(lines::add);
        }
        return lines;
    }

    private double scoreLine(String line, Set<String> terms, boolean contactQuestion, boolean projectQuestion) {
        String normalized = line.toLowerCase(Locale.ROOT);
        String compact = normalized.replaceAll("\\s+", "");
        double score = 0;
        for (String term : terms) {
            String normalizedTerm = term.toLowerCase(Locale.ROOT);
            if (normalized.contains(normalizedTerm) || compact.contains(normalizedTerm.replaceAll("\\s+", ""))) {
                score += Math.min(4, Math.max(1, normalizedTerm.length() / 2.0));
            }
        }
        if (contactQuestion && containsAny(line, "电话", "手机", "邮箱", "@")) {
            score += 20;
        }
        if (projectQuestion && containsAny(line, "项目经历", "技术栈", "核心职责", "系统", "平台")) {
            score += 8;
        }
        return score;
    }

    private boolean containsAny(String value, String... needles) {
        if (value == null) {
            return false;
        }
        return Arrays.stream(needles).anyMatch(value::contains);
    }

    private String cleanLine(String line) {
        return line == null ? "" : line.replaceAll("\\s+", " ").trim();
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private String normalizeBaseUrl(String baseUrl) {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private String env(String name) {
        return Optional.ofNullable(System.getenv(name)).orElse("").trim();
    }

    private String envOrDefault(String name, String fallback) {
        String value = env(name);
        return value.isBlank() ? fallback : value;
    }
}



record AnswerSnippet(String source, int chunkIndex, String text, double score) {
}

record ResumeStructure(List<ResumeProject> projects, List<WorkExperience> workExperiences) {
}

record ResumeProject(String name, java.time.YearMonth start, java.time.YearMonth end, String techStack, String source, int chunkIndex) {
    String display() {
        String base = name + " " + period();
        return techStack == null || techStack.isBlank() ? base : base + "；" + techStack;
    }

    String period() {
        return format(start) + " - " + format(end);
    }

    private String format(java.time.YearMonth value) {
        return value == null ? "" : String.format(Locale.ROOT, "%04d.%02d", value.getYear(), value.getMonthValue());
    }
}

record WorkExperience(String company, String role, java.time.YearMonth start, java.time.YearMonth end, String source, int chunkIndex) {
    String display() {
        return company + (role.isBlank() ? "" : "-" + role) + " " + format(start) + " - " + format(end);
    }

    private String format(java.time.YearMonth value) {
        return value == null ? "" : String.format(Locale.ROOT, "%04d.%02d", value.getYear(), value.getMonthValue());
    }
}

class ResumeStructureExtractor {
    private static final Pattern DATE_RANGE = Pattern.compile("(\\d{4})\\.(\\d{2})\\s*-\\s*(\\d{4})\\.(\\d{2})");

    static ResumeStructure extract(List<KnowledgeChunk> sources) {
        if (sources == null || sources.isEmpty()) {
            return new ResumeStructure(List.of(), List.of());
        }
        Map<String, ResumeProject> projects = new LinkedHashMap<>();
        Map<String, WorkExperience> workExperiences = new LinkedHashMap<>();
        sources.stream()
                .sorted(Comparator.comparingInt(KnowledgeChunk::chunkIndex))
                .forEach(source -> extractSource(source, projects, workExperiences));
        return new ResumeStructure(new ArrayList<>(projects.values()), new ArrayList<>(workExperiences.values()));
    }

    private static void extractSource(KnowledgeChunk source, Map<String, ResumeProject> projects, Map<String, WorkExperience> workExperiences) {
        List<String> lines = splitLines(source.content());
        boolean inProjects = "项目经历".equals(source.section());
        boolean inWork = "工作经历".equals(source.section()) || "实习经历".equals(source.section());
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.equals("工作经历")) {
                inWork = true;
                inProjects = false;
                continue;
            }
            if (line.equals("专业技能")) {
                inWork = false;
                continue;
            }
            if (line.equals("项目经历")) {
                inProjects = true;
                inWork = false;
                continue;
            }
            if (inWork) {
                Optional<WorkExperience> work = parseWorkExperience(line, source);
                work.ifPresent(item -> workExperiences.putIfAbsent(item.display(), item));
            }
            if (inProjects) {
                Optional<ResumeProject> project = parseProject(line, i + 1 < lines.size() ? lines.get(i + 1) : "", source);
                project.ifPresent(item -> projects.putIfAbsent(item.name() + item.start() + item.end(), item));
            }
        }
    }

    private static Optional<ResumeProject> parseProject(String line, String nextLine, KnowledgeChunk source) {
        var matcher = DATE_RANGE.matcher(line);
        if (!matcher.find() || isNonProjectDateLine(line)) {
            return Optional.empty();
        }
        String name = clean(line.substring(0, matcher.start()));
        if (name.isBlank()) {
            return Optional.empty();
        }
        String techStack = nextLine.startsWith("技术栈") ? clean(nextLine) : "";
        return Optional.of(new ResumeProject(name, yearMonth(matcher.group(1), matcher.group(2)), yearMonth(matcher.group(3), matcher.group(4)), techStack, source.source(), source.chunkIndex()));
    }

    private static Optional<WorkExperience> parseWorkExperience(String line, KnowledgeChunk source) {
        var matcher = DATE_RANGE.matcher(line);
        if (!matcher.find() || line.contains("大学")) {
            return Optional.empty();
        }
        String prefix = clean(line.substring(0, matcher.start()));
        if (prefix.isBlank()) {
            return Optional.empty();
        }
        String[] parts = prefix.split("-", 2);
        String company = clean(parts[0]);
        String role = parts.length > 1 ? clean(parts[1]) : "";
        if (company.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new WorkExperience(company, role, yearMonth(matcher.group(1), matcher.group(2)), yearMonth(matcher.group(3), matcher.group(4)), source.source(), source.chunkIndex()));
    }

    private static boolean isNonProjectDateLine(String line) {
        return line.contains("大学") || line.contains("JAVA开发") || line.contains("公司");
    }

    private static java.time.YearMonth yearMonth(String year, String month) {
        return java.time.YearMonth.of(Integer.parseInt(year), Integer.parseInt(month));
    }

    private static List<String> splitLines(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        return Arrays.stream(content.split("\\R+"))
                .map(ResumeStructureExtractor::clean)
                .filter(line -> !line.isBlank())
                .toList();
    }

    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }
}

enum ResumeAnswerIntent {
    LATEST_PROJECT,
    LIST_PROJECTS,
    COUNT_PROJECTS,
    COUNT_WORK_EXPERIENCE,
    CONTACT_INFO,
    SKILL_SUMMARY,
    GENERIC_KB_ANSWER;

    static ResumeAnswerIntent detect(String question) {
        String text = question == null ? "" : question.trim();
        if (containsAny(text, "电话", "手机", "联系方式", "联系", "邮箱")) {
            return CONTACT_INFO;
        }
        if (containsAny(text, "最新", "最近") && containsAny(text, "项目")) {
            return LATEST_PROJECT;
        }
        if (containsAny(text, "几个项目", "多少个项目", "项目数量")) {
            return COUNT_PROJECTS;
        }
        if (containsAny(text, "几段工作经历", "几段经历", "多少段工作", "几家公司", "工作经历数量")) {
            return COUNT_WORK_EXPERIENCE;
        }
        if (containsAny(text, "有哪些项目", "项目有哪些", "做过哪些项目", "项目经历")) {
            return LIST_PROJECTS;
        }
        if (containsAny(text, "会哪些技术", "熟悉什么", "专业技能", "技术能力", "技能")) {
            return SKILL_SUMMARY;
        }
        return GENERIC_KB_ANSWER;
    }

    boolean isProjectIntent() {
        return this == LATEST_PROJECT || this == LIST_PROJECTS || this == COUNT_PROJECTS;
    }

    private static boolean containsAny(String value, String... needles) {
        return Arrays.stream(needles).anyMatch(value::contains);
    }
}

class ContextCompressor {
    CompressedContext compress(String query, List<ChunkHit> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return new CompressedContext("", List.of());
        }
        List<String> queryTokens = Tokenizer.tokens(query);
        List<ChunkHit> selected = chunks.stream()
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(5)
                .toList();
        StringBuilder context = new StringBuilder();
        for (ChunkHit chunk : selected) {
            String content = selectRelevantSentences(chunk.content(), queryTokens);
            context.append("来源：").append(chunk.source()).append(" #").append(chunk.chunkIndex()).append("\n")
                    .append(content).append("\n\n");
        }
        return new CompressedContext(context.toString().trim(), selected);
    }

    private String selectRelevantSentences(String content, List<String> queryTokens) {
        List<String> lines = Arrays.stream(content.split("(?<=[。！？!?\\n])"))
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .toList();
        if (lines.isEmpty()) {
            return trim(content, 600);
        }
        List<String> selected = lines.stream()
                .filter(line -> {
                    Set<String> lineTokens = new HashSet<>(Tokenizer.tokens(line));
                    return queryTokens.stream().anyMatch(lineTokens::contains);
                })
                .limit(4)
                .toList();
        return selected.isEmpty() ? trim(content, 600) : trim(String.join("\n", selected), 900);
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}

class GroundingChecker {
    GroundingCheckResult check(GroundingCheckRequest request) {
        String answer = request.answer() == null ? "" : request.answer().trim();
        List<KnowledgeChunk> sources = request.sources() == null ? List.of() : request.sources();
        if (answer.isBlank()) {
            return new GroundingCheckResult("FAIL", List.of("回答为空"), "返回低置信拒答");
        }
        if (answer.contains("暂未查询到") || answer.contains("未在当前知识库")) {
            return new GroundingCheckResult("PASS", List.of(), "");
        }
        if (answer.startsWith("根据当前知识库资料：") && answer.contains("来源：")) {
            return new GroundingCheckResult("PASS", List.of(), "");
        }
        if (sources.isEmpty()) {
            return new GroundingCheckResult("FAIL", List.of("回答没有任何知识库来源"), "必须拒答或补充来源");
        }
        boolean hasCitation = sources.stream().anyMatch(source -> answer.contains(source.source()) || answer.contains("source") || answer.contains("来源"));
        Set<String> sourceTokens = new HashSet<>();
        sources.forEach(source -> sourceTokens.addAll(Tokenizer.tokens(source.content())));
        List<String> answerTokens = Tokenizer.tokens(answer).stream().filter(token -> token.length() > 1).toList();
        long supported = answerTokens.stream().filter(sourceTokens::contains).count();
        double supportRatio = answerTokens.isEmpty() ? 0 : (double) supported / answerTokens.size();
        if (!hasCitation) {
            return new GroundingCheckResult("FAIL", List.of("回答缺少来源引用"), "补充来源文档和切片编号");
        }
        if (supportRatio < 0.18) {
            return new GroundingCheckResult("FAIL", List.of("回答内容与知识库上下文重合度过低"), "删除无依据内容或拒答");
        }
        return new GroundingCheckResult("PASS", List.of(), "");
    }
}

class MutableChunkHit {
    final String chunkId;
    final String docId;
    final String content;
    final String source;
    final String section;
    final int page;
    final int chunkIndex;
    double vectorScore;
    double keywordScore;

    private MutableChunkHit(String chunkId, String docId, String content, String source, String section, int page, int chunkIndex) {
        this.chunkId = chunkId;
        this.docId = docId;
        this.content = content;
        this.source = source;
        this.section = section;
        this.page = page;
        this.chunkIndex = chunkIndex;
    }

    static MutableChunkHit from(KnowledgeChunk chunk) {
        MutableChunkHit hit = new MutableChunkHit(chunk.id(), chunk.documentId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex());
        hit.vectorScore = chunk.score();
        return hit;
    }

    MutableChunkHit withScores(double vectorScore, double keywordScore) {
        this.vectorScore = vectorScore;
        this.keywordScore = keywordScore;
        return this;
    }

    ChunkHit toHit(String query, double denseWeight, double bm25Weight) {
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


class KeywordTerms {
    private static final Pattern TERM = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9_]{2,}");
    private static final Set<String> STOP_TERMS = Set.of("这个", "那个", "什么", "怎么", "如何", "问题", "一下", "还有", "可以", "多少", "哪些", "他的", "她的", "它的");

    static List<String> extract(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        var matcher = TERM.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String term = matcher.group().trim();
            if (!term.isBlank() && !isStopTerm(term)) {
                terms.add(term);
                if (containsHan(term)) {
                    terms.addAll(chineseNgrams(term));
                }
            }
        }
        return terms.stream().distinct().toList();
    }

    private static boolean isStopTerm(String term) {
        return STOP_TERMS.contains(term);
    }

    private static boolean containsHan(String term) {
        return term.codePoints().anyMatch(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
    }

    private static List<String> chineseNgrams(String term) {
        List<String> chars = term.codePoints()
                .mapToObj(codePoint -> new String(Character.toChars(codePoint)))
                .toList();
        if (chars.size() < 2) {
            return List.of();
        }
        List<String> grams = new ArrayList<>();
        for (int size = 2; size <= Math.min(4, chars.size()); size++) {
            for (int i = 0; i + size <= chars.size(); i++) {
                String gram = String.join("", chars.subList(i, i + size));
                if (!isStopTerm(gram)) {
                    grams.add(gram);
                }
            }
        }
        return grams;
    }
}

class Tokenizer {
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]|[A-Za-z0-9_]+|[\\p{Punct}]");

    static List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group().trim();
            if (!token.isBlank() && !isPunctuation(token)) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private static boolean isPunctuation(String token) {
        return token.length() == 1 && Pattern.matches("\\p{Punct}", token);
    }
}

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

record IndexedChunk(KnowledgeChunk chunk, Vector embedding) {
}

record ScoredChunk(KnowledgeChunk chunk, double score) {
}
