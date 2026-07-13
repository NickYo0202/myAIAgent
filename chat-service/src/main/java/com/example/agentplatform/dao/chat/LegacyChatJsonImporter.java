package com.example.agentplatform.dao.chat;

import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Component
@DependsOn("chatSchemaInitializer")
public class LegacyChatJsonImporter {
    private static final Logger log = LoggerFactory.getLogger(LegacyChatJsonImporter.class);
    private final ChatSessionMapper mapper;
    private final ChatPersistenceRepository repository;
    private final ObjectMapper objectMapper;
    private final Path sessionsPath;

    @Autowired
    public LegacyChatJsonImporter(ChatSessionMapper mapper, ChatPersistenceRepository repository,
                                  ObjectMapper objectMapper) {
        this(mapper, repository, objectMapper,
                Path.of(System.getenv().getOrDefault("CHAT_MEMORY_PATH", "/data/chat")).resolve("sessions.json"));
    }

    LegacyChatJsonImporter(ChatSessionMapper mapper, ChatPersistenceRepository repository,
                           ObjectMapper objectMapper, Path sessionsPath) {
        this.mapper = mapper;
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.sessionsPath = sessionsPath;
    }

    @PostConstruct
    public void importIfNeeded() {
        if (mapper.countSessions() > 0 || !Files.isRegularFile(sessionsPath)) {
            return;
        }
        try {
            List<Map<String, Object>> sessions = objectMapper.readValue(
                    Files.readString(sessionsPath, StandardCharsets.UTF_8), new TypeReference<>() { });
            int importedMessages = 0;
            for (Map<String, Object> session : sessions) {
                String sessionId = text(session.get("id"));
                if (sessionId.isBlank()) {
                    continue;
                }
                String userId = defaultText(session.get("userId"), "legacy-import");
                repository.ensureSession(sessionId, defaultText(session.get("title"), "Imported Chat"), userId);
                if (session.get("messages") instanceof List<?> messages) {
                    for (Object item : messages) {
                        if (!(item instanceof Map<?, ?> message)) {
                            continue;
                        }
                        String content = text(message.get("content"));
                        repository.appendCompleted(new AppendChatMessageCommand(
                                sessionId, userId, defaultText(message.get("role"), "user"), content,
                                intValue(message.get("tokenCount")), null, null, Map.of(),
                                instant(message.get("createTime"))));
                        importedMessages++;
                    }
                }
                mapper.updateImportedSummary(sessionId, text(session.get("summary")));
            }
            log.info("chat_legacy_json_imported sessions={} messages={} source={}",
                    sessions.size(), importedMessages, sessionsPath);
        } catch (Exception exception) {
            log.warn("chat_legacy_json_import_failed source={}", sessionsPath, exception);
        }
    }

    private String defaultText(Object value, String fallback) {
        String text = text(value);
        return text.isBlank() ? fallback : text;
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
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

    private Instant instant(Object value) {
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return Instant.now();
        }
    }
}
