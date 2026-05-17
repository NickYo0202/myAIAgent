package com.example.agentplatform.chat;

import com.example.agentplatform.common.ApiResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.redisson.api.RLock;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/chat")
class ChatController {
    private final ChatMemoryStore memoryStore;
    private final Map<String, ChatSession> sessions;
    private final QueryRewriteService queryRewriteService = new QueryRewriteService();
    private final KnowledgeAnswerRouter knowledgeAnswerRouter = new KnowledgeAnswerRouter();
    private final MemoryService memoryService;
    private final LongTermMemoryService longTermMemoryService;
    private final ChatRedisCache redisCache;
    private final ChatSessionLock sessionLock;

    ChatController(LongTermMemoryService longTermMemoryService, ChatMemoryStore memoryStore, ChatRedisCache redisCache, ChatSessionLock sessionLock) {
        this.longTermMemoryService = longTermMemoryService;
        this.memoryStore = memoryStore;
        this.sessions = new ConcurrentHashMap<>(memoryStore.loadSessions());
        this.memoryService = new MemoryService(memoryStore, sessions);
        this.redisCache = redisCache;
        this.sessionLock = sessionLock;
    }

    @PostMapping("/session")
    ApiResponse<ChatSession> createSession(@RequestBody(required = false) CreateSessionRequest request) {
        String id = UUID.randomUUID().toString();
        String title = request == null || request.title() == null ? "New Chat" : request.title();
        ChatSession session = new ChatSession(id, title, "", Instant.now(), Instant.now(), new ArrayList<>());
        sessions.put(id, session);
        memoryStore.saveSessions(sessions);
        redisCache.saveSession(session, recentMessages(session, 10));
        return ApiResponse.success(session);
    }

    @PostMapping("/send")
    ApiResponse<ChatMessage> send(@RequestBody SendMessageRequest request) {
        ChatSession session = session(request.sessionId(), "Recovered Chat");
        ChatLockAttempt lock = sessionLock.tryLock(session.id());
        if (lock.conflict()) {
            return ApiResponse.failure("当前会话正在生成中，请稍后再试");
        }
        try {
            redisCache.markGenerating(session.id());
            ChatMessage userMessage = new ChatMessage(UUID.randomUUID().toString(), "user", request.content(), estimateTokens(request.content()), false, Map.of(), Instant.now());
            session.messages().add(userMessage);
            List<ChatMessage> recent = recentMessages(session, 10);
            String rewrittenQuery = queryRewriteService.rewrite(request.content(), recent, session.summary());
            List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70);
            String memoryContext = longTermMemoryService.buildPromptContext(memories);
            String answer = knowledgeAnswerRouter.answer(request.content(), rewrittenQuery, session.summary(), recent, memoryContext);
            ChatMessage assistantMessage = new ChatMessage(UUID.randomUUID().toString(), "assistant", answer, estimateTokens(answer), false, Map.of("rewrittenQuery", rewrittenQuery), Instant.now());
            session.messages().add(assistantMessage);
            ChatSession updated = updateSession(session, memoryService.updateSummaryIfNeeded(session));
            longTermMemoryService.captureAfterChat(updated, userMessage.id(), request.content(), answer);
            memoryStore.saveSessions(sessions);
            redisCache.saveSession(updated, recentMessages(updated, 10));
            return ApiResponse.success(assistantMessage);
        } finally {
            lock.lock().ifPresent(item -> {
                try {
                    if (item.isHeldByCurrentThread()) {
                        item.unlock();
                    }
                } catch (Exception ignored) {
                }
            });
        }
    }

    @GetMapping("/session/{sessionId}/state")
    ApiResponse<Map<String, Object>> state(@PathVariable("sessionId") String sessionId) {
        return ApiResponse.success(redisCache.state(sessionId).orElseGet(() -> Map.of("status", "UNKNOWN")));
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<String> stream(@RequestParam String sessionId, @RequestParam String content,
                        @RequestParam(defaultValue = "deepseek") String model) {
        ChatSession session = session(sessionId, "Stream Chat");
        String rewrittenQuery = queryRewriteService.rewrite(content, recentMessages(session, 10), session.summary());
        List<LongTermMemoryHit> memories = longTermMemoryService.search(rewrittenQuery, 5, 0.70);
        String answer = knowledgeAnswerRouter.answer(content, rewrittenQuery, session.summary(), recentMessages(session, 10), longTermMemoryService.buildPromptContext(memories));
        return Flux.fromArray(answer.split(" "))
                .delayElements(Duration.ofMillis(80))
                .map(token -> "data: " + token + "\n\n")
                .concatWithValues("data: [DONE]\n\n");
    }

    private ChatSession session(String sessionId, String fallbackTitle) {
        String id = sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
        return sessions.computeIfAbsent(id, key -> new ChatSession(key, fallbackTitle, "", Instant.now(), Instant.now(), new ArrayList<>()));
    }

    private List<ChatMessage> recentMessages(ChatSession session, int limit) {
        int from = Math.max(0, session.messages().size() - limit);
        return new ArrayList<>(session.messages().subList(from, session.messages().size()));
    }

    private ChatSession updateSession(ChatSession session, String summary) {
        ChatSession updated = new ChatSession(session.id(), session.title(), summary, session.createTime(), Instant.now(), session.messages());
        sessions.put(session.id(), updated);
        return updated;
    }

    private int estimateTokens(String text) {
        return text == null || text.isBlank() ? 0 : Math.max(1, text.length() / 2);
    }

    private String buildPrompt(ChatSession session, String current) {
        int from = Math.max(0, session.messages().size() - 8);
        StringBuilder prompt = new StringBuilder("You are an enterprise AI assistant.\n");
        session.messages().subList(from, session.messages().size())
                .forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        return prompt.append("user: ").append(current).toString();
    }

    private String buildPrompt(ChatSession session) {
        int from = Math.max(0, session.messages().size() - 8);
        StringBuilder prompt = new StringBuilder("You are an enterprise AI assistant.\n");
        session.messages().subList(from, session.messages().size())
                .forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        return prompt.toString();
    }
}

record CreateSessionRequest(String title) {
}

record SendMessageRequest(String sessionId, String content, String model) {
}

record ChatSession(String id, String title, String summary, Instant createTime, Instant updateTime, List<ChatMessage> messages) {
}

record ChatMessage(String id, String role, String content, int tokenCount, boolean summarized, Map<String, Object> metadata, Instant createTime) {
}

record QueryRewriteRequest(String sessionId, String userQuery) {
}

record QueryRewriteResponse(String rewrittenQuery) {
}

record SummaryUpdateRequest(String sessionId) {
}

record LongTermMemorySaveRequest(String sessionId, String content, String memoryType, double importanceScore) {
}

record LongTermMemorySearchRequest(String query, int topK) {
}

record UserMemory(String id, String userId, String memoryType, String content, double importanceScore, String sourceSessionId, Instant createTime) {
}

@RestController
@RequestMapping("/api/query")
class QueryRewriteController {
    private final ChatMemoryStore memoryStore;
    private final QueryRewriteService rewriteService = new QueryRewriteService();

    QueryRewriteController(ChatMemoryStore memoryStore) {
        this.memoryStore = memoryStore;
    }

    @PostMapping("/rewrite")
    ApiResponse<QueryRewriteResponse> rewrite(@RequestBody QueryRewriteRequest request) {
        ChatSession session = memoryStore.loadSessions().get(request.sessionId());
        List<ChatMessage> messages = session == null ? List.of() : session.messages();
        String summary = session == null ? "" : session.summary();
        String rewritten = rewriteService.rewrite(request.userQuery(), tail(messages, 10), summary);
        return ApiResponse.success(new QueryRewriteResponse(rewritten));
    }

    private List<ChatMessage> tail(List<ChatMessage> messages, int limit) {
        int from = Math.max(0, messages.size() - limit);
        return messages.subList(from, messages.size());
    }
}

@RestController
@RequestMapping("/api/memory")
class MemoryController {
    private final ChatMemoryStore memoryStore;
    private final Map<String, ChatSession> sessions;
    private final MemoryService memoryService;
    private final LongTermMemoryService longTermMemoryService;

    MemoryController(LongTermMemoryService longTermMemoryService, ChatMemoryStore memoryStore) {
        this.longTermMemoryService = longTermMemoryService;
        this.memoryStore = memoryStore;
        this.sessions = new ConcurrentHashMap<>(memoryStore.loadSessions());
        this.memoryService = new MemoryService(memoryStore, sessions);
    }

    @PostMapping("/summary/update")
    ApiResponse<ChatSession> updateSummary(@RequestBody SummaryUpdateRequest request) {
        ChatSession session = sessions.get(request.sessionId());
        if (session == null) {
            return ApiResponse.failure("会话不存在");
        }
        ChatSession updated = new ChatSession(session.id(), session.title(), memoryService.updateSummary(session), session.createTime(), Instant.now(), session.messages());
        sessions.put(updated.id(), updated);
        memoryStore.saveSessions(sessions);
        return ApiResponse.success(updated);
    }

    @PostMapping("/long-term/save")
    ApiResponse<LongTermMemoryView> save(@RequestBody LongTermMemorySaveRequest request) {
        return ApiResponse.success(longTermMemoryService.saveManual(request));
    }

    @PostMapping("/long-term/search")
    ApiResponse<List<LongTermMemoryHit>> search(@RequestBody LongTermMemorySearchRequest request) {
        return ApiResponse.success(longTermMemoryService.search(request));
    }

    @GetMapping("/list")
    ApiResponse<List<LongTermMemoryView>> list() {
        return ApiResponse.success(longTermMemoryService.listActive());
    }

    @PostMapping("/save")
    ApiResponse<LongTermMemoryView> saveMemory(@RequestBody LongTermMemorySaveRequest request) {
        return ApiResponse.success(longTermMemoryService.saveManual(request));
    }

    @PostMapping("/search")
    ApiResponse<List<LongTermMemoryHit>> searchMemory(@RequestBody LongTermMemorySearchRequest request) {
        return ApiResponse.success(longTermMemoryService.search(request));
    }

    @DeleteMapping("/{memoryId}")
    ApiResponse<Map<String, Object>> delete(@PathVariable("memoryId") long memoryId) {
        boolean deleted = longTermMemoryService.delete(memoryId);
        return ApiResponse.success(Map.of("memoryId", memoryId, "deleted", deleted));
    }

    @PostMapping("/clear")
    ApiResponse<MemoryClearResult> clear() {
        return ApiResponse.success(new MemoryClearResult(longTermMemoryService.clear()));
    }

    @GetMapping("/settings")
    ApiResponse<MemorySetting> settings() {
        return ApiResponse.success(longTermMemoryService.settings());
    }

    @PostMapping("/settings")
    ApiResponse<MemorySetting> updateSettings(@RequestBody MemorySettingRequest request) {
        return ApiResponse.success(longTermMemoryService.updateSettings(request));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ApiResponse<Void> badRequest(IllegalArgumentException exception) {
        return ApiResponse.failure(exception.getMessage());
    }
}


class QueryRewriteService {
    String rewrite(String userQuery, List<ChatMessage> recentMessages, String summary) {
        if (userQuery == null || userQuery.isBlank()) {
            return "";
        }
        String query = userQuery.trim();
        if (!needsContext(query)) {
            return query;
        }
        String topic = latestTopic(recentMessages);
        if (topic.isBlank()) {
            topic = summary == null ? "" : summary.trim();
        }
        if (topic.isBlank()) {
            return query;
        }
        return trim(topic, 120) + "。当前追问：" + query;
    }

    private boolean needsContext(String query) {
        if (isStandaloneKnowledgeQuestion(query)) {
            return false;
        }
        List<String> signals = List.of("这个", "那个", "它", "继续", "还有", "上面", "刚才", "怎么配置", "怎么处理", "有什么风险");
        return query.length() <= 20 || signals.stream().anyMatch(query::contains);
    }

    private boolean isStandaloneKnowledgeQuestion(String query) {
        return containsAny(query, "最新的项目", "最近的项目", "有哪些项目", "项目有哪些", "几个项目", "多少个项目", "项目数量",
                "几段工作经历", "多少段工作", "几家公司", "工作经历数量", "电话", "手机", "联系方式", "邮箱", "会哪些技术", "熟悉什么", "专业技能");
    }

    private boolean containsAny(String value, String... needles) {
        return Arrays.stream(needles).anyMatch(value::contains);
    }

    private String latestTopic(List<ChatMessage> recentMessages) {
        if (recentMessages == null) {
            return "";
        }
        for (int i = recentMessages.size() - 1; i >= 0; i--) {
            ChatMessage message = recentMessages.get(i);
            if ("user".equals(message.role()) && message.content() != null && message.content().length() > 8) {
                return message.content();
            }
        }
        return "";
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}

class MemoryService {
    private final ChatMemoryStore memoryStore;
    private final Map<String, ChatSession> sessions;
    private final int recentMessageLimit = Integer.parseInt(System.getenv().getOrDefault("MEMORY_RECENT_MESSAGE_LIMIT", "10"));
    private final int summaryTriggerTokens = Integer.parseInt(System.getenv().getOrDefault("MEMORY_SUMMARY_TRIGGER_TOKENS", "6000"));

    MemoryService(ChatMemoryStore memoryStore, Map<String, ChatSession> sessions) {
        this.memoryStore = memoryStore;
        this.sessions = sessions;
    }

    String updateSummaryIfNeeded(ChatSession session) {
        int totalTokens = session.messages().stream().filter(message -> !message.summarized()).mapToInt(ChatMessage::tokenCount).sum();
        long unsummarizedMessages = session.messages().stream().filter(message -> !message.summarized()).count();
        if (totalTokens < summaryTriggerTokens && unsummarizedMessages <= recentMessageLimit) {
            return session.summary();
        }
        return updateSummary(session);
    }

    String updateSummary(ChatSession session) {
        List<ChatMessage> messages = session.messages();
        int keepFrom = Math.max(0, messages.size() - recentMessageLimit);
        List<ChatMessage> older = messages.subList(0, keepFrom);
        if (older.isEmpty()) {
            return session.summary();
        }
        StringBuilder summary = new StringBuilder();
        if (session.summary() != null && !session.summary().isBlank()) {
            summary.append(session.summary()).append("\n");
        }
        summary.append("已确认上下文：");
        older.stream().limit(30).forEach(message -> summary.append("\n- ").append(message.role()).append(": ").append(trim(message.content(), 120)));
        return trim(summary.toString(), 2000);
    }

    void saveLongTermMemoryIfUseful(ChatSession session, String content) {
        if (content == null || content.length() < 12) {
            return;
        }
        List<String> signals = List.of("我希望", "我想", "优先", "不要", "使用", "项目", "长期", "以后");
        if (signals.stream().noneMatch(content::contains)) {
            return;
        }
        UserMemory memory = new UserMemory(UUID.randomUUID().toString(), "dev-user", "preference", content, 0.70, session.id(), Instant.now());
        memoryStore.saveMemory(memory);
    }

    List<UserMemory> searchLongTermMemory(String query, int topK) {
        List<String> queryTokens = tokens(query);
        int limit = topK <= 0 ? 5 : Math.min(topK, 10);
        return memoryStore.loadMemories().stream()
                .sorted(Comparator.comparingDouble((UserMemory memory) -> score(queryTokens, memory.content())).reversed())
                .limit(limit)
                .toList();
    }

    private double score(List<String> queryTokens, String content) {
        Set<String> contentTokens = new HashSet<>(tokens(content));
        if (queryTokens.isEmpty()) {
            return 0;
        }
        return (double) queryTokens.stream().filter(contentTokens::contains).count() / queryTokens.size();
    }

    private List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^\\p{IsHan}A-Za-z0-9_]+"))
                .filter(token -> !token.isBlank())
                .toList();
    }

    private String trim(String value, int max) {
        return value == null ? "" : value.length() <= max ? value : value.substring(0, max) + "...";
    }
}

@Component
class ChatMemoryStore {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ChatSessionMapper mapper;
    private final Path sessionsPath;
    private final Path memoriesPath;

    ChatMemoryStore(ChatSessionMapper mapper) {
        this(mapper, Path.of(System.getenv().getOrDefault("CHAT_MEMORY_PATH", "/data/chat")));
    }

    ChatMemoryStore(ChatSessionMapper mapper, Path basePath) {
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
    void initialize() {
        if (mapper == null) {
            return;
        }
        mapper.createSessionTable();
        mapper.createMessageTable();
        if (mapper.loadSessions().isEmpty() && Files.exists(sessionsPath)) {
            Map<String, ChatSession> legacy = loadJsonSessions();
            if (!legacy.isEmpty()) {
                saveSessions(legacy);
            }
        }
    }

    Map<String, ChatSession> loadSessions() {
        if (mapper != null) {
            Map<String, ChatSession> loaded = loadMysqlSessions();
            if (!loaded.isEmpty()) {
                return loaded;
            }
        }
        return loadJsonSessions();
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
                ChatSession session = new ChatSession(value(row.get("id")), value(row.get("title")), value(row.get("summary")), instantValue(row.get("createTime")), instantValue(row.get("updateTime")), messages);
                if (!session.id().isBlank()) {
                    result.put(session.id(), session);
                }
            }
            return result;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    void saveSessions(Map<String, ChatSession> sessions) {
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
                        new ArrayList<>(messages.getOrDefault(id, List.of()))
                ));
            }
            return result;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private void saveMysqlSessions(Map<String, ChatSession> sessions) {
        for (ChatSession session : sessions.values()) {
            mapper.upsertSession(session.id(), session.title(), session.summary(), Timestamp.from(session.createTime()), Timestamp.from(session.updateTime()));
            mapper.deleteMessages(session.id());
            List<ChatMessageRow> messages = session.messages().stream()
                    .map(message -> new ChatMessageRow(message.id(), message.role(), message.content(), message.tokenCount(), message.summarized(), writeJson(message.metadata()), Timestamp.from(message.createTime())))
                    .toList();
            if (!messages.isEmpty()) {
                mapper.insertMessages(session.id(), messages);
            }
        }
    }

    List<UserMemory> loadMemories() {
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

    void saveMemory(UserMemory memory) {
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

class KnowledgeAnswerRouter {
    private static final String UNKNOWN_ANSWER = "不知道。当前知识库中没有找到可回答这个问题的依据。";

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String ragBaseUrl = System.getenv().getOrDefault("RAG_BASE_URL", "http://rag-service:8083/api/rag").trim();

    String answer(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String memoryContext) {
        if (originalQuestion == null || originalQuestion.isBlank()) {
            return UNKNOWN_ANSWER;
        }
        Optional<String> knowledgeAnswer = queryKnowledgeBase(originalQuestion, rewrittenQuery, summary, recentMessages);
        if (knowledgeAnswer.isPresent()) {
            return knowledgeAnswer.get();
        }
        if (memoryContext != null && !memoryContext.isBlank()) {
            return new ModelRouter().chat("deepseek", buildMemoryPrompt(originalQuestion, rewrittenQuery, summary, recentMessages, memoryContext));
        }
        return UNKNOWN_ANSWER;
    }

    private String buildMemoryPrompt(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String memoryContext) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业级 AI Agent 平台中的中文助手。\n");
        prompt.append("请优先根据长期记忆回答用户偏好、项目背景、长期约束类问题；不要把长期记忆伪装成知识库事实。\n");
        if (summary != null && !summary.isBlank()) {
            prompt.append("\n【会话摘要】\n").append(summary).append('\n');
        }
        prompt.append("\n").append(memoryContext).append('\n');
        if (recentMessages != null && !recentMessages.isEmpty()) {
            prompt.append("\n【最近消息】\n");
            recentMessages.stream().limit(8).forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        }
        prompt.append("\n【当前问题】\n").append(rewrittenQuery == null || rewrittenQuery.isBlank() ? originalQuestion : rewrittenQuery);
        return prompt.toString();
    }

    private Optional<String> queryKnowledgeBase(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages) {
        Map<String, Object> body = Map.of("question", rewrittenQuery == null || rewrittenQuery.isBlank() ? originalQuestion : rewrittenQuery, "topK", 5);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(ragBaseUrl) + "/query"))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            if (!(payload.get("code") instanceof Number code) || code.intValue() != 0) {
                return Optional.empty();
            }
            Object data = payload.get("data");
            if (!(data instanceof Map<?, ?> dataMap)) {
                return Optional.empty();
            }
            Object sources = dataMap.get("sources");
            if (!(sources instanceof List<?> sourceList) || sourceList.isEmpty()) {
                return Optional.empty();
            }
            Object answer = dataMap.get("answer");
            if (answer instanceof String text && !text.isBlank() && isUsefulKnowledgeAnswer(text)) {
                return Optional.of(text.trim());
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private boolean isUsefulKnowledgeAnswer(String answer) {
        String text = answer.trim();
        List<String> refusalSignals = List.of(
                "无法回答",
                "无法找到",
                "没有找到",
                "未找到",
                "未包含",
                "没有任何内容",
                "资料不足",
                "无法给出",
                "不能回答"
        );
        return refusalSignals.stream().noneMatch(text::contains);
    }

    private String normalizeBaseUrl(String baseUrl) {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}

class ModelRouter {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String deepSeekApiKey = System.getenv().getOrDefault("DEEPSEEK_API_KEY", "").trim();
    private final String deepSeekBaseUrl = System.getenv().getOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com").trim();
    private final String deepSeekModel = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-chat").trim();
    private final String qwenApiKey = System.getenv().getOrDefault("QWEN_API_KEY", "").trim();
    private final String qwenBaseUrl = System.getenv().getOrDefault("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1").trim();
    private final String qwenModel = System.getenv().getOrDefault("QWEN_MODEL", "qwen3.6-plus").trim();

    String chat(String model, String prompt) {
        if (!deepSeekApiKey.isBlank()) {
            Optional<String> deepSeekAnswer = callChatCompletion(deepSeekBaseUrl, deepSeekApiKey, deepSeekModel, prompt);
            if (deepSeekAnswer.isPresent()) {
                return deepSeekAnswer.get();
            }
        }
        if (!qwenApiKey.isBlank()) {
            Optional<String> qwenAnswer = callChatCompletion(qwenBaseUrl, qwenApiKey, qwenModel, prompt);
            if (qwenAnswer.isPresent()) {
                return qwenAnswer.get();
            }
        }
        return localAnswer(prompt);
    }

    private Optional<String> callChatCompletion(String baseUrl, String apiKey, String model, String prompt) {
        Map<String, Object> body = Map.of(
                "model", model,
                "stream", false,
                "messages", List.of(
                        Map.of("role", "system", "content", "你是企业级 AI Agent 平台中的中文助手，回答要直接、可执行。"),
                        Map.of("role", "user", "content", prompt)
                )
        );
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> httpResponse = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (httpResponse.statusCode() < 200 || httpResponse.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> response = objectMapper.readValue(
                    httpResponse.body(),
                    new TypeReference<>() {
                    }
            );
            Object choices = response.get("choices");
            if (choices instanceof List<?> choiceList && !choiceList.isEmpty()
                    && choiceList.get(0) instanceof Map<?, ?> firstChoice) {
                Object message = firstChoice.get("message");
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

    private String normalizeBaseUrl(String baseUrl) {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private String localAnswer(String prompt) {
        String question = latestUserInput(prompt);
        StringBuilder answer = new StringBuilder();
        answer.append("DeepSeek 优先、Qwen 兜底调用已启用，但当前模型服务暂时不可用。\n\n");
        answer.append("你刚才的问题是：").append(question).append("\n\n");
        answer.append("这个平台当前已启动网关、认证、聊天、RAG、Agent、图片、模型服务和 Python Agent。");
        answer.append("配置 DEEPSEEK_API_KEY 和 QWEN_API_KEY 后，聊天模式会先调用 DeepSeek，失败后自动调用 Qwen。");
        return answer.toString();
    }

    private String latestUserInput(String prompt) {
        return Arrays.stream(prompt.split("\\R"))
                .filter(line -> line.startsWith("user: "))
                .reduce((first, second) -> second)
                .map(line -> line.substring("user: ".length()).trim())
                .filter(line -> !line.isBlank())
                .orElse("未提供问题");
    }
}
