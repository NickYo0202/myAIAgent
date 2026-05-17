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

