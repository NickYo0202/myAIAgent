package com.example.agentplatform.dao.rag;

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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Instant;
import java.util.*;

public class DocumentCatalog {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Path path;
    private final RagMysql mysql;
    private final List<DocumentSummary> memoryDocuments;

    private DocumentCatalog(Path path, RagMysql mysql) {
        this(path, mysql, null);
    }

    private DocumentCatalog(Path path, RagMysql mysql, List<DocumentSummary> memoryDocuments) {
        this.path = path;
        this.mysql = mysql;
        this.memoryDocuments = memoryDocuments;
    }

    public static DocumentCatalog fromEnv(RagMapper ragMapper) {
        String value = Optional.ofNullable(System.getenv("RAG_METADATA_PATH")).orElse("/data/rag/documents.json").trim();
        return new DocumentCatalog(Path.of(value.isBlank() ? "/data/rag/documents.json" : value), RagMysql.fromEnv(ragMapper));
    }

    public static DocumentCatalog inMemory() {
        return new DocumentCatalog(null, RagMysql.fromEnv(null), new ArrayList<>());
    }

    public List<DocumentSummary> load() {
        if (memoryDocuments != null) {
            return List.copyOf(memoryDocuments);
        }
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
                result.add(new DocumentSummary(documentId, name, contentType.isBlank() ? "application/octet-stream" : contentType, chunkCount, createTime,
                        stringValue(row.get("ownerUserId")), stringValue(row.get("visibility"))));
            }
            return result;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public void save(List<DocumentSummary> documents) {
        if (memoryDocuments != null) {
            memoryDocuments.clear();
            memoryDocuments.addAll(documents == null ? List.of() : documents);
            return;
        }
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
                        row.put("ownerUserId", summary.ownerUserId());
                        row.put("visibility", summary.visibility());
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
