package com.example.agentplatform.dao.chat;

import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.example.agentplatform.domain.chat.ChatMessagePage;
import com.example.agentplatform.domain.chat.ChatSessionState;
import com.example.agentplatform.domain.chat.ChatSummaryTask;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ChatPersistenceRepository {
    private static final int MAX_VERSION_ATTEMPTS = 3;
    private static final Logger log = LoggerFactory.getLogger(ChatPersistenceRepository.class);

    private final ChatSessionMapper mapper;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ChatPersistenceRepository(ChatSessionMapper mapper) {
        this.mapper = mapper;
    }

    public Optional<ChatSessionState> findSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> row = mapper.findSession(sessionId);
        return row == null || row.isEmpty() ? Optional.empty() : Optional.of(session(row));
    }

    @Transactional
    public ChatSessionState ensureSession(String sessionId, String title, String userId) {
        Map<String, Object> row = mapper.findSession(sessionId);
        if (row == null || row.isEmpty()) {
            Instant now = Instant.now();
            mapper.insertEnterpriseSession(sessionId, userId, title == null ? "New Chat" : title,
                    Timestamp.from(now));
            row = mapper.findSession(sessionId);
        }
        if (row == null || row.isEmpty()) {
            throw new IllegalStateException("failed to create chat session: " + sessionId);
        }
        if (!userId.equals(value(row, "user_id"))) {
            throw new IllegalArgumentException("session owner mismatch");
        }
        return session(row);
    }

    public List<ChatMessage> recentMessages(String sessionId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return mapper.loadRecentMessages(sessionId, safeLimit).stream().map(this::message).toList();
    }

    public Optional<ChatMessage> findMessageByClientId(String sessionId, String clientMessageId) {
        if (clientMessageId == null || clientMessageId.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> row = mapper.findMessageByClientId(sessionId, clientMessageId);
        return row == null || row.isEmpty() ? Optional.empty() : Optional.of(message(row));
    }

    public Optional<ChatMessage> findReplyToMessage(String messageId) {
        Map<String, Object> row = mapper.findReplyToMessage(messageId);
        return row == null || row.isEmpty() ? Optional.empty() : Optional.of(message(row));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ChatMessage appendCompleted(AppendChatMessageCommand command) {
        return append(command, "COMPLETED");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ChatMessage createGenerating(AppendChatMessageCommand command) {
        if (!"assistant".equals(command.role())) {
            throw new IllegalArgumentException("only assistant messages can be GENERATING");
        }
        return append(command, "GENERATING");
    }

    public long updateGeneratingSnapshot(String messageId, long expectedRevision, String content, int tokenCount) {
        int updated = mapper.updateGeneratingSnapshot(messageId, expectedRevision, content == null ? "" : content,
                Math.max(0, tokenCount), Timestamp.from(Instant.now()));
        if (updated == 0) {
            throw new OptimisticChatMessageException(messageId, expectedRevision);
        }
        return expectedRevision + 1;
    }

    public long finishGenerating(String messageId, long expectedRevision, String content, int tokenCount,
                                 String status, Map<String, Object> metadata) {
        if (!java.util.Set.of("COMPLETED", "CANCELLED", "FAILED").contains(status)) {
            throw new IllegalArgumentException("invalid terminal message status: " + status);
        }
        int updated = mapper.finishGenerating(messageId, expectedRevision, content == null ? "" : content,
                Math.max(0, tokenCount), status, json(metadata), Timestamp.from(Instant.now()));
        if (updated == 0) {
            throw new OptimisticChatMessageException(messageId, expectedRevision);
        }
        return expectedRevision + 1;
    }

    public int failStaleGenerating(Instant cutoff) {
        return mapper.failStaleGenerating(Timestamp.from(cutoff), Timestamp.from(Instant.now()));
    }

    public Optional<ChatSummaryTask> requestSummaryIfEligible(String sessionId) {
        for (int attempt = 0; attempt < MAX_VERSION_ATTEMPTS; attempt++) {
            Map<String, Object> candidate = mapper.findSummaryCandidate(sessionId);
            if (candidate == null || candidate.isEmpty()) {
                return Optional.empty();
            }
            long upToSequence = longValue(candidate, "candidate_up_to", 0);
            long requested = longValue(candidate, "summary_requested_up_to_sequence", 0);
            long messageCount = longValue(candidate, "candidate_count", 0);
            long tokenCount = longValue(candidate, "candidate_tokens", 0);
            if (upToSequence <= requested || (messageCount < 20 && tokenCount < 6000)) {
                return Optional.empty();
            }
            long version = longValue(candidate, "version", 0);
            if (mapper.raiseSummaryRequested(sessionId, version, upToSequence) == 1) {
                return Optional.of(new ChatSummaryTask(sessionId, upToSequence));
            }
            log.warn("chat_summary_watermark_cas_conflict sessionId={} expectedVersion={} attempt={}",
                    sessionId, version, attempt + 1);
        }
        throw new OptimisticChatSessionException(sessionId);
    }

    public List<ChatMessage> messagesForSummary(ChatSummaryTask task, long afterSequence) {
        return mapper.loadMessagesRange(task.sessionId(), afterSequence, task.upToSequence()).stream()
                .map(this::message).toList();
    }

    public boolean completeSummary(ChatSummaryTask task, long expectedVersion, String summary) {
        String limited = summary == null ? "" : summary.substring(0, Math.min(2000, summary.length()));
        return mapper.updateSummaryCas(task.sessionId(), expectedVersion, task.upToSequence(), limited,
                Timestamp.from(Instant.now())) == 1;
    }

    public List<ChatSummaryTask> pendingSummaryTasks(int limit) {
        return mapper.findPendingSummaryTasks(Math.max(1, Math.min(limit, 1000))).stream()
                .map(row -> new ChatSummaryTask(value(row, "session_id"), longValue(row, "up_to_sequence")))
                .toList();
    }

    public ChatMessagePage messagePage(String sessionId, Long beforeSequence, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        long before = beforeSequence == null || beforeSequence <= 0 ? Long.MAX_VALUE : beforeSequence;
        List<ChatMessage> descending = new java.util.ArrayList<>(mapper.loadUnifiedMessagePage(
                sessionId, before, safeLimit + 1).stream().map(this::message).toList());
        boolean hasMore = descending.size() > safeLimit;
        if (hasMore) {
            descending.remove(descending.size() - 1);
        }
        java.util.Collections.reverse(descending);
        Long nextBefore = hasMore && !descending.isEmpty() ? descending.get(0).sequenceNo() : null;
        return new ChatMessagePage(List.copyOf(descending), nextBefore, hasMore);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int archiveEligibleBatch(Instant now) {
        Timestamp archivedAt = Timestamp.from(now);
        List<Map<String, Object>> candidates = mapper.lockArchiveCandidates(
                Timestamp.from(now.minus(30, ChronoUnit.DAYS)), 20);
        int archivedTotal = 0;
        for (Map<String, Object> candidate : candidates) {
            if (archivedTotal >= 1000) {
                break;
            }
            String sessionId = value(candidate, "id");
            long version = longValue(candidate, "version", 0);
            long lastSequence = longValue(candidate, "last_message_sequence", 0);
            long hotCount = longValue(candidate, "hot_message_count", 0);
            Instant lastActivity = instant(candidate, "last_activity_time", now);
            boolean idle = lastActivity.isBefore(now.minus(30, ChronoUnit.DAYS));
            int retain = idle ? 20 : 100;
            if (!idle && hotCount <= 500) {
                continue;
            }
            long target = Math.max(0, lastSequence - retain);
            if (target == 0) {
                continue;
            }
            long summaryUpTo = longValue(candidate, "summary_up_to_sequence", 0);
            if (summaryUpTo < target) {
                mapper.raiseSummaryRequested(sessionId, version, target);
                continue;
            }
            int remaining = 1000 - archivedTotal;
            mapper.archiveMessages(sessionId, target, remaining, archivedAt);
            int deleted = mapper.deleteArchivedHotMessages(sessionId, target, remaining);
            if (deleted == 0) {
                continue;
            }
            Long maxArchived = mapper.maxArchivedSequence(sessionId);
            long archivedUpTo = maxArchived == null ? 0 : maxArchived;
            if (mapper.updateArchiveWatermark(sessionId, version, deleted, archivedUpTo, archivedAt) == 0) {
                throw new OptimisticChatSessionException(sessionId);
            }
            archivedTotal += deleted;
        }
        return archivedTotal;
    }

    private ChatMessage append(AppendChatMessageCommand command, String status) {
        for (int attempt = 0; attempt < MAX_VERSION_ATTEMPTS; attempt++) {
            Map<String, Object> session = mapper.findSession(command.sessionId());
            if (session == null || session.isEmpty()) {
                throw new IllegalArgumentException("session not found: " + command.sessionId());
            }
            if (!command.userId().equals(value(session, "user_id"))) {
                throw new IllegalArgumentException("session owner mismatch");
            }
            if (command.clientMessageId() != null && !command.clientMessageId().isBlank()) {
                Map<String, Object> existing = mapper.findMessageByClientId(command.sessionId(), command.clientMessageId());
                if (existing != null && !existing.isEmpty()) {
                    return message(existing);
                }
            }
            long version = longValue(session, "version");
            long sequence = longValue(session, "next_message_sequence");
            Instant now = command.createTime() == null ? Instant.now() : command.createTime();
            if (mapper.advanceSessionForAppend(command.sessionId(), command.userId(), version, Timestamp.from(now)) == 0) {
                log.warn("chat_session_cas_conflict sessionId={} expectedVersion={} attempt={}",
                        command.sessionId(), version, attempt + 1);
                continue;
            }
            ChatMessageInsert insert = new ChatMessageInsert(
                    UUID.randomUUID().toString(), command.sessionId(), sequence,
                    blankToNull(command.clientMessageId()), blankToNull(command.replyToMessageId()),
                    command.role(), command.content(), Math.max(0, command.tokenCount()), status, 0L,
                    json(command.metadata()), Timestamp.from(now), Timestamp.from(now)
            );
            mapper.insertMessage(insert);
            return new ChatMessage(insert.id(), insert.role(), insert.content(), insert.tokenCount(), false,
                    command.metadata(), now, sequence, insert.status(), insert.clientMessageId(),
                    insert.replyToMessageId(), insert.contentRevision(), now);
        }
        throw new OptimisticChatSessionException(command.sessionId());
    }

    private ChatMessage message(Map<String, Object> row) {
        Instant createTime = instant(row, "create_time");
        return new ChatMessage(value(row, "id"), value(row, "role"), value(row, "content"),
                intValue(row, "token_count"), false, readMap(value(row, "metadata")), createTime,
                longValue(row, "sequence_no"), value(row, "status"), nullableValue(row, "client_message_id"),
                nullableValue(row, "reply_to_message_id"), longValue(row, "content_revision"),
                instant(row, "update_time"));
    }

    private ChatSessionState session(Map<String, Object> row) {
        Instant updateTime = instantOrNow(row, "update_time");
        return new ChatSessionState(
                value(row, "id"), value(row, "user_id"), value(row, "title"), value(row, "summary"),
                longValue(row, "version", 0), longValue(row, "next_message_sequence", 1),
                longValue(row, "last_message_sequence", 0), longValue(row, "summary_version", 0),
                longValue(row, "summary_up_to_sequence", 0), longValue(row, "summary_requested_up_to_sequence", 0),
                longValue(row, "message_count", 0), longValue(row, "hot_message_count", 0),
                longValue(row, "archived_up_to_sequence", 0), instant(row, "last_activity_time", updateTime),
                instant(row, "create_time", updateTime), updateTime
        );
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception exception) {
            return "{}";
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() { });
        } catch (Exception exception) {
            return Map.of();
        }
    }

    private String value(Map<String, Object> row, String key) {
        Object value = column(row, key);
        return value == null ? "" : String.valueOf(value);
    }

    private String nullableValue(Map<String, Object> row, String key) {
        String value = value(row, key);
        return value.isBlank() ? null : value;
    }

    private long longValue(Map<String, Object> row, String key) {
        Object value = column(row, key);
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    private long longValue(Map<String, Object> row, String key, long fallback) {
        Object value = column(row, key);
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    private int intValue(Map<String, Object> row, String key) {
        return (int) longValue(row, key);
    }

    private Instant instant(Map<String, Object> row, String key) {
        return instant(row, key, Instant.now());
    }

    private Instant instantOrNow(Map<String, Object> row, String key) {
        return instant(row, key, Instant.now());
    }

    private Instant instant(Map<String, Object> row, String key, Instant fallback) {
        Object value = column(row, key);
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.time.LocalDateTime localDateTime) {
            return localDateTime.toInstant(java.time.ZoneOffset.UTC);
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        return value == null || String.valueOf(value).isBlank() ? fallback : Instant.parse(String.valueOf(value));
    }

    private Object column(Map<String, Object> row, String key) {
        if (row.containsKey(key)) {
            return row.get(key);
        }
        String camel = toCamelCase(key);
        return row.containsKey(camel) ? row.get(camel) : row.get(key.toUpperCase());
    }

    private String toCamelCase(String value) {
        StringBuilder result = new StringBuilder();
        boolean upper = false;
        for (char character : value.toCharArray()) {
            if (character == '_') {
                upper = true;
            } else if (upper) {
                result.append(Character.toUpperCase(character));
                upper = false;
            } else {
                result.append(character);
            }
        }
        return result.toString();
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
