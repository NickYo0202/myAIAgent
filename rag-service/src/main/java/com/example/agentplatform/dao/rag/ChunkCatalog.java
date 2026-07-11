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

import java.util.*;

public class ChunkCatalog {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Path path;
    private final RagMysql mysql;
    private final List<KnowledgeChunk> memoryChunks;

    private ChunkCatalog(Path path, RagMysql mysql) {
        this(path, mysql, null);
    }

    private ChunkCatalog(Path path, RagMysql mysql, List<KnowledgeChunk> memoryChunks) {
        this.path = path;
        this.mysql = mysql;
        this.memoryChunks = memoryChunks;
    }

    public static ChunkCatalog fromEnv(RagMapper ragMapper) {
        String value = Optional.ofNullable(System.getenv("RAG_CHUNKS_PATH")).orElse("/data/rag/chunks.json").trim();
        return new ChunkCatalog(Path.of(value.isBlank() ? "/data/rag/chunks.json" : value), RagMysql.fromEnv(ragMapper));
    }

    public static ChunkCatalog inMemory() {
        return new ChunkCatalog(null, RagMysql.fromEnv(null), new ArrayList<>());
    }

    public List<KnowledgeChunk> load() {
        if (memoryChunks != null) {
            return List.copyOf(memoryChunks);
        }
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
                        0,
                        stringValue(row.get("ownerUserId")),
                        stringValue(row.get("visibility"))
                ));
            }
            return result;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public void save(List<KnowledgeChunk> chunks) {
        if (memoryChunks != null) {
            memoryChunks.clear();
            memoryChunks.addAll(chunks == null ? List.of() : chunks);
            return;
        }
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
                        row.put("ownerUserId", chunk.ownerUserId());
                        row.put("visibility", chunk.visibility());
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
