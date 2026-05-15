package com.example.agentplatform.rag;

import com.example.agentplatform.common.ApiResponse;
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
import org.springframework.http.MediaType;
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
import java.text.BreakIterator;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@SpringBootApplication
public class RagApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/rag")
class RagController {
    private final DocumentParser documentParser = new DocumentParser();
    private final RagRuntime ragRuntime = RagRuntime.fromEnv();
    private final KnowledgeBase knowledgeBase = ragRuntime.knowledgeBase();
    private final RagAnswerGenerator answerGenerator = new RagAnswerGenerator();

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

    @DeleteMapping("/documents/{documentId}")
    ApiResponse<DocumentDeleteResult> deleteDocument(@PathVariable("documentId") String documentId) {
        return ApiResponse.success(knowledgeBase.delete(documentId));
    }

    @PostMapping("/query")
    ApiResponse<RagAnswer> query(@RequestBody RagQuery request) {
        int topK = request.topK() <= 0 ? 5 : Math.min(request.topK(), 12);
        RetrieveRequest retrieveRequest = new RetrieveRequest(null, "default", null, request.question(), request.question(), 20, 20, topK);
        List<ChunkHit> hits = knowledgeBase.retrieve(retrieveRequest);
        List<KnowledgeChunk> sources = hits.stream().map(ChunkHit::toKnowledgeChunk).toList();
        String answer = hits.isEmpty()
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

    private RagRuntime(KnowledgeBase knowledgeBase) {
        this.knowledgeBase = knowledgeBase;
    }

    static RagRuntime fromEnv() {
        EmbeddingModel localEmbedding = new LocalEmbeddingModel();
        EmbeddingModel embeddingModel = "bge".equalsIgnoreCase(envOrDefault("RAG_EMBEDDING_PROVIDER", "local"))
                ? new FallbackEmbeddingModel(new BgeEmbeddingModel(), localEmbedding)
                : localEmbedding;
        InMemoryVectorStore fallbackStore = new InMemoryVectorStore(new SimpleReranker());
        VectorStore vectorStore = "milvus".equalsIgnoreCase(envOrDefault("RAG_VECTOR_STORE", "local"))
                ? new FallbackVectorStore(new MilvusVectorStore(embeddingModel.dimensions()), fallbackStore)
                : fallbackStore;
        return new RagRuntime(new KnowledgeBase(new Chunker(), embeddingModel, vectorStore, DocumentCatalog.fromEnv(), ChunkCatalog.fromEnv(), doubleEnvOrDefault("RAG_MIN_SCORE", 0.65)));
    }

    KnowledgeBase knowledgeBase() {
        return knowledgeBase;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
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

class KnowledgeBase {
    private final Map<String, DocumentSummary> documents = new ConcurrentHashMap<>();
    private final Chunker chunker;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;
    private final DocumentCatalog documentCatalog;
    private final ChunkCatalog chunkCatalog;
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final SimpleReranker reranker = new SimpleReranker();
    private final double minScore;

    KnowledgeBase(Chunker chunker, EmbeddingModel embeddingModel, VectorStore vectorStore, DocumentCatalog documentCatalog, ChunkCatalog chunkCatalog, double minScore) {
        this.chunker = chunker;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.documentCatalog = documentCatalog;
        this.chunkCatalog = chunkCatalog;
        this.minScore = minScore;
        restoreDocuments();
        restoreChunks();
    }

    DocumentIngestResult ingest(DocumentSource source) {
        List<String> texts = chunker.split(source.content(), 512, 50);
        List<String> chunkIds = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            String chunkId = UUID.randomUUID().toString();
            KnowledgeChunk chunk = new KnowledgeChunk(chunkId, source.id(), source.name(), i + 1, texts.get(i), 0.0);
            vectorStore.add(chunk, embeddingModel.embed(texts.get(i)));
            chunks.put(chunkId, chunk);
            chunkIds.add(chunkId);
        }
        documents.put(source.id(), new DocumentSummary(source.id(), source.name(), source.contentType(), texts.size(), source.createTime()));
        persistDocuments();
        persistChunks();
        return new DocumentIngestResult(source.id(), source.name(), texts.size(), chunkIds);
    }

    List<ChunkHit> retrieve(RetrieveRequest request) {
        String query = expandQuery(firstNotBlank(request.rewrittenQuery(), request.originalQuery()));
        int vectorTopN = positiveOrDefault(request.vectorTopN(), 20);
        int keywordTopN = positiveOrDefault(request.keywordTopN(), 20);
        int finalTopK = Math.min(positiveOrDefault(request.finalTopK(), 5), 12);
        if (query.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        Map<String, MutableChunkHit> merged = new LinkedHashMap<>();
        for (KnowledgeChunk chunk : search(query, vectorTopN)) {
            MutableChunkHit hit = merged.computeIfAbsent(chunk.id(), id -> MutableChunkHit.from(chunk));
            hit.vectorScore = Math.max(hit.vectorScore, chunk.score());
        }
        for (ChunkHit keywordHit : keywordSearch(query, keywordTopN)) {
            MutableChunkHit hit = merged.computeIfAbsent(keywordHit.chunkId(), id -> MutableChunkHit.from(keywordHit.toKnowledgeChunk()));
            hit.keywordScore = Math.max(hit.keywordScore, keywordHit.keywordScore());
        }
        return merged.values().stream()
                .map(hit -> hit.toHit(query))
                .filter(hit -> hit.rerankScore() >= minScore)
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(finalTopK)
                .toList();
    }

    List<ChunkHit> rerank(String query, List<ChunkHit> inputChunks, int finalTopK) {
        if (inputChunks == null || inputChunks.isEmpty()) {
            return List.of();
        }
        int limit = Math.min(positiveOrDefault(finalTopK, 5), inputChunks.size());
        return inputChunks.stream()
                .map(hit -> MutableChunkHit.from(hit.toKnowledgeChunk()).withScores(hit.vectorScore(), hit.keywordScore()).toHit(query))
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(limit)
                .toList();
    }

    RagEvaluationResult evaluate(RagEvaluationRequest request) {
        List<RagEvalQuestion> questions = request.questions() == null ? List.of() : request.questions();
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
            if (hit) {
                hitCount++;
                reciprocalRankSum += 1.0 / firstRank;
            }
            double recall = expected.isEmpty() ? 0 : (double) matched / expected.size();
            recallSum += recall;
            items.add(new RagEvaluationItem(question.question(), hit, firstRank, recall, hits.stream().map(ChunkHit::chunkId).toList()));
        }
        int total = questions.size();
        return new RagEvaluationResult(total, (double) hitCount / total, recallSum / total, reciprocalRankSum / total, items);
    }

    List<KnowledgeChunk> search(String question, int topK) {
        if (question == null || question.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return vectorStore.search(question, embeddingModel.embed(question), Math.max(topK * 5, topK))
                .stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .limit(topK)
                .toList();
    }

    List<DocumentSummary> documents() {
        return documents.values().stream()
                .sorted(Comparator.comparing(DocumentSummary::createTime).reversed())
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
        persistDocuments();
        persistChunks();
        return new DocumentDeleteResult(documentId, existing.name(), existing.chunkCount());
    }

    private List<ChunkHit> keywordSearch(String query, int topK) {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        List<String> queryTokens = Tokenizer.tokens(query);
        if (queryTokens.isEmpty()) {
            return List.of();
        }
        return chunks.values().stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .map(chunk -> {
                    double score = keywordScore(query, queryTokens, chunk.content());
                    return new ChunkHit(chunk.id(), chunk.documentId(), "default", chunk.content(), chunk.source(), "", 0, chunk.chunkIndex(), 0, score, score);
                })
                .filter(hit -> hit.keywordScore() > 0)
                .sorted(Comparator.comparingDouble(ChunkHit::keywordScore).reversed())
                .limit(topK)
                .toList();
    }

    private double keywordScore(String query, List<String> queryTokens, String content) {
        List<String> terms = KeywordTerms.extract(query);
        if (terms.isEmpty()) {
            return 0;
        }
        String normalizedContent = content.toLowerCase(Locale.ROOT);
        String compactContent = normalizedContent.replaceAll("\\s+", "");
        List<String> matchedTerms = terms.stream()
                .filter(term -> normalizedContent.contains(term) || compactContent.contains(term.replaceAll("\\s+", "")))
                .toList();
        if (matchedTerms.isEmpty()) {
            return 0;
        }
        double coverage = (double) matchedTerms.size() / terms.size();
        double importantTermBoost = matchedTerms.stream().anyMatch(term -> term.length() >= 2) ? 0.72 : 0;
        String normalizedQuery = query.toLowerCase(Locale.ROOT);
        double exactBoost = normalizedContent.contains(normalizedQuery) || compactContent.contains(normalizedQuery.replaceAll("\\s+", "")) ? 0.35 : 0;
        return Math.min(1.0, Math.max(coverage, importantTermBoost) + exactBoost);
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

    private DocumentCatalog(Path path) {
        this.path = path;
    }

    static DocumentCatalog fromEnv() {
        String value = Optional.ofNullable(System.getenv("RAG_METADATA_PATH")).orElse("/data/rag/documents.json").trim();
        return new DocumentCatalog(Path.of(value.isBlank() ? "/data/rag/documents.json" : value));
    }

    List<DocumentSummary> load() {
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

    private ChunkCatalog(Path path) {
        this.path = path;
    }

    static ChunkCatalog fromEnv() {
        String value = Optional.ofNullable(System.getenv("RAG_CHUNKS_PATH")).orElse("/data/rag/chunks.json").trim();
        return new ChunkCatalog(Path.of(value.isBlank() ? "/data/rag/chunks.json" : value));
    }

    List<KnowledgeChunk> load() {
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
                result.add(new KnowledgeChunk(id, documentId, source, intValue(row.get("chunkIndex")), content, 0));
            }
            return result;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    void save(List<KnowledgeChunk> chunks) {
        try {
            Files.createDirectories(path.getParent());
            List<Map<String, Object>> rows = chunks.stream()
                    .map(chunk -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", chunk.id());
                        row.put("documentId", chunk.documentId());
                        row.put("source", chunk.source());
                        row.put("chunkIndex", chunk.chunkIndex());
                        row.put("content", chunk.content());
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
}

class Chunker {
    List<String> split(String content, int targetTokens, int overlapTokens) {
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
    private final String answerMode = envOrDefault("RAG_ANSWER_MODE", "extractive");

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
        boolean inProjects = false;
        boolean inWork = false;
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
        MutableChunkHit hit = new MutableChunkHit(chunk.id(), chunk.documentId(), chunk.content(), chunk.source(), "", 0, chunk.chunkIndex());
        hit.vectorScore = chunk.score();
        return hit;
    }

    MutableChunkHit withScores(double vectorScore, double keywordScore) {
        this.vectorScore = vectorScore;
        this.keywordScore = keywordScore;
        return this;
    }

    ChunkHit toHit(String query) {
        double overlap = lexicalOverlap(query, content);
        double combinedScore = vectorScore * 0.55 + keywordScore * 0.35 + overlap * 0.10;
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

record KnowledgeChunk(String id, String documentId, String source, int chunkIndex, String content, double score) {
    KnowledgeChunk withScore(double newScore) {
        return new KnowledgeChunk(id, documentId, source, chunkIndex, content, newScore);
    }
}

record RagAnswer(String answer, List<KnowledgeChunk> sources) {
}


record RetrieveRequest(Long userId, String kbId, String sessionId, String originalQuery, String rewrittenQuery, Integer vectorTopN, Integer keywordTopN, Integer finalTopK) {
}

record ChunkHit(String chunkId, String docId, String kbId, String content, String source, String section, int page, int chunkIndex, double vectorScore, double keywordScore, double rerankScore) {
    KnowledgeChunk toKnowledgeChunk() {
        return new KnowledgeChunk(chunkId, docId, source, chunkIndex, content, rerankScore);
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

record RagEvaluationRequest(String kbId, Integer vectorTopN, Integer keywordTopN, Integer finalTopK, List<RagEvalQuestion> questions) {
}

record RagEvalQuestion(String question, List<String> expectedChunkIds, List<String> answerKeywords) {
}

record RagEvaluationResult(int total, double hitRateAtK, double recallAtK, double mrr, List<RagEvaluationItem> items) {
}

record RagEvaluationItem(String question, boolean hit, int firstRank, double recall, List<String> returnedChunkIds) {
}

record Vector(double[] values) {
}

record IndexedChunk(KnowledgeChunk chunk, Vector embedding) {
}

record ScoredChunk(KnowledgeChunk chunk, double score) {
}
