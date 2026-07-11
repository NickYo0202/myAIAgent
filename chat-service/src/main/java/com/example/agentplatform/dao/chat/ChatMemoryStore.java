package com.example.agentplatform.dao.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.*;

@Component

public class ChatMemoryStore {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ChatSessionMapper mapper;
    private final Path sessionsPath;
    private final Path memoriesPath;

    @Autowired
    public ChatMemoryStore(ChatSessionMapper mapper) {
        this(mapper, Path.of(System.getenv().getOrDefault("CHAT_MEMORY_PATH", "/data/chat")));
    }

    public ChatMemoryStore(ChatSessionMapper mapper, Path basePath) {
        this.mapper = mapper;
        this.sessionsPath = basePath.resolve("sessions.json");
        this.memoriesPath = basePath.resolve("user_memories.json");
    }

    private ChatMemoryStore(ChatSessionMapper mapper, Path sessionsPath, Path memoriesPath) {
        this.mapper = mapper;
        this.sessionsPath = sessionsPath;
        this.memoriesPath = memoriesPath;
    }

    static ChatMemoryStore fromEnv() {
        Path base = Path.of(System.getenv().getOrDefault("CHAT_MEMORY_PATH", "/data/chat"));
        return new ChatMemoryStore(null, base.resolve("sessions.json"), base.resolve("user_memories.json"));
    }

    @PostConstruct
    public void initialize() {
        if (mapper == null) {
            return;
        }
        mapper.createSessionTable();
        migrateSessionTable();
        mapper.createMessageTable();
        if (mapper.loadSessions().isEmpty() && Files.exists(sessionsPath)) {
            Map<String, ChatSession> legacy = loadJsonSessions();
            if (!legacy.isEmpty()) {
                saveSessions(legacy);
            }
        }
    }

    public Map<String, ChatSession> loadSessions() {
        if (mapper != null) {
            Map<String, ChatSession> loaded = loadMysqlSessions();
            if (!loaded.isEmpty()) {
                return loaded;
            }
        }
        return loadJsonSessions();
    }

    private void migrateSessionTable() {
        try {
            mapper.addSessionUserIdColumn();
        } catch (RuntimeException exception) {
            if (!isDuplicateColumnError(exception)) {
                throw exception;
            }
        }
    }

    private Map<String, ChatSession> loadJsonSessions() {
        if (!Files.exists(sessionsPath)) {
            return Map.of();
        }
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(Files.readString(sessionsPath, StandardCharsets.UTF_8), new TypeReference<>() {});
            Map<String, ChatSession> result = new LinkedHashMap<>();
            for (Map<String, Object> row : rows) {
                List<ChatMessage> messages = new ArrayList<>();
                Object rawMessages = row.get("messages");
                if (rawMessages instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> map) {
                            messages.add(new ChatMessage(value(map.get("id")), value(map.get("role")), value(map.get("content")), intValue(map.get("tokenCount")), boolValue(map.get("summarized")), Map.of(), instantValue(map.get("createTime"))));
                        }
                    }
                }
                ChatSession session = new ChatSession(value(row.get("id")), value(row.get("title")), value(row.get("summary")), instantValue(row.get("createTime")), instantValue(row.get("updateTime")), messages, value(row.get("userId")));
                if (!session.id().isBlank()) {
                    result.put(session.id(), session);
                }
            }
            return result;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    public void saveSessions(Map<String, ChatSession> sessions) {
        if (mapper != null) {
            saveMysqlSessions(sessions);
            return;
        }
        saveJsonSessions(sessions);
    }

    private void saveJsonSessions(Map<String, ChatSession> sessions) {
        try {
            Files.createDirectories(sessionsPath.getParent());
            List<Map<String, Object>> rows = sessions.values().stream().map(session -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", session.id());
                row.put("userId", session.userId());
                row.put("title", session.title());
                row.put("summary", session.summary());
                row.put("createTime", session.createTime().toString());
                row.put("updateTime", session.updateTime().toString());
                row.put("messages", session.messages().stream().map(message -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", message.id());
                    item.put("role", message.role());
                    item.put("content", message.content());
                    item.put("tokenCount", message.tokenCount());
                    item.put("summarized", message.summarized());
                    item.put("metadata", message.metadata());
                    item.put("createTime", message.createTime().toString());
                    return item;
                }).toList());
                return row;
            }).toList();
            Files.writeString(sessionsPath, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(rows), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private Map<String, ChatSession> loadMysqlSessions() {
        try {
            Map<String, List<ChatMessage>> messages = new LinkedHashMap<>();
            for (Map<String, Object> row : mapper.loadMessages()) {
                String sessionId = value(columnValue(row, "session_id"));
                if (sessionId.isBlank()) {
                    continue;
                }
                messages.computeIfAbsent(sessionId, ignored -> new ArrayList<>()).add(new ChatMessage(
                        value(columnValue(row, "id")),
                        value(columnValue(row, "role")),
                        value(columnValue(row, "content")),
                        intValue(columnValue(row, "token_count")),
                        boolValue(columnValue(row, "summarized")),
                        readMap(value(columnValue(row, "metadata"))),
                        instantValue(columnValue(row, "create_time"))
                ));
            }
            Map<String, ChatSession> result = new LinkedHashMap<>();
            for (Map<String, Object> row : mapper.loadSessions()) {
                String id = value(columnValue(row, "id"));
                if (id.isBlank()) {
                    continue;
                }
                result.put(id, new ChatSession(
                        id,
                        value(columnValue(row, "title")),
                        value(columnValue(row, "summary")),
                        instantValue(columnValue(row, "create_time")),
                        instantValue(columnValue(row, "update_time")),
                        new ArrayList<>(messages.getOrDefault(id, List.of())),
                        value(columnValue(row, "user_id"))
                ));
            }
            return result;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private void saveMysqlSessions(Map<String, ChatSession> sessions) {
        for (ChatSession session : sessions.values()) {
            mapper.upsertSession(session.id(), session.userId(), session.title(), session.summary(), Timestamp.from(session.createTime()), Timestamp.from(session.updateTime()));
            mapper.deleteMessages(session.id());
            List<ChatMessageRow> messages = session.messages().stream()
                    .map(message -> new ChatMessageRow(message.id(), message.role(), message.content(), message.tokenCount(), message.summarized(), writeJson(message.metadata()), Timestamp.from(message.createTime())))
                    .toList();
            if (!messages.isEmpty()) {
                mapper.insertMessages(session.id(), messages);
            }
        }
    }

    public List<UserMemory> loadMemories() {
        if (!Files.exists(memoriesPath)) {
            return List.of();
        }
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(Files.readString(memoriesPath, StandardCharsets.UTF_8), new TypeReference<>() {});
            List<UserMemory> memories = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                memories.add(new UserMemory(value(row.get("id")), value(row.get("userId")), value(row.get("memoryType")), value(row.get("content")), doubleValue(row.get("importanceScore")), value(row.get("sourceSessionId")), instantValue(row.get("createTime"))));
            }
            return memories;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public void saveMemory(UserMemory memory) {
        List<UserMemory> memories = new ArrayList<>(loadMemories());
        memories.add(memory);
        try {
            Files.createDirectories(memoriesPath.getParent());
            List<Map<String, Object>> rows = memories.stream().map(item -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", item.id());
                row.put("userId", item.userId());
                row.put("memoryType", item.memoryType());
                row.put("content", item.content());
                row.put("importanceScore", item.importanceScore());
                row.put("sourceSessionId", item.sourceSessionId());
                row.put("createTime", item.createTime().toString());
                return row;
            }).toList();
            Files.writeString(memoriesPath, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(rows), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private String value(Object value) {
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

    private boolean boolValue(Object value) {
        return value instanceof Boolean bool && bool;
    }

    private boolean isDuplicateColumnError(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(Locale.ROOT);
                if (lower.contains("duplicate column")
                        || lower.contains("column already exists")
                        || lower.contains("already exists")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private Instant instantValue(Object value) {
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
        String camel = toCamelCase(column);
        if (row.containsKey(camel)) {
            return row.get(camel);
        }
        return row.get(column.toUpperCase(Locale.ROOT));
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

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
