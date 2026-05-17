package com.example.agentplatform.dao.rag;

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

public class RagMysql {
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

    public boolean enabled() {
        return enabled;
    }

    public List<DocumentSummary> loadDocuments() {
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

    public void replaceDocuments(List<DocumentSummary> documents) {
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

    public List<KnowledgeChunk> loadChunks() {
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

    public void replaceChunks(List<KnowledgeChunk> chunks) {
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

    public RagEvalDataset createDataset(String kbId, String name, String description, List<RagEvalQuestion> questions) {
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

    public List<RagEvalDataset> datasets() {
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

    public List<RagEvalQuestion> questions(String datasetId) {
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
