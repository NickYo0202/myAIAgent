package com.example.agentplatform.chat;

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
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
class LongTermMemoryService {
    private static final Set<String> MEMORY_TYPES = Set.of(
            "project", "preference", "constraint", "technical_decision", "profile", "todo", "fact", "other"
    );
    private static final List<String> EXPLICIT_SAVE_SIGNALS = List.of("记住", "以后", "后续统一", "从现在开始", "这个项目固定用", "我的偏好是");
    private static final List<String> LONG_TERM_SIGNALS = List.of("我希望", "我想", "优先", "不要", "使用", "项目", "长期", "以后", "统一", "固定", "偏好");
    private static final List<String> SENSITIVE_SIGNALS = List.of("密码", "token", "api key", "apikey", "私钥", "cookie", "身份证", "银行卡");

    private final LongTermMemoryProperties properties;
    private final LongTermMemoryRepository repository;
    private final MemoryEmbeddingModel embeddingModel;
    private final MemoryVectorStore vectorStore;
    private final MemoryExtractor extractor;

    LongTermMemoryService(DataSource dataSource, LongTermMemoryProperties properties) {
        this.properties = properties;
        this.repository = new LongTermMemoryRepository(dataSource);
        MemoryEmbeddingModel localEmbedding = new LocalMemoryEmbeddingModel(properties.embeddingDimensions());
        this.embeddingModel = "bge".equalsIgnoreCase(properties.embeddingProvider())
                ? new FallbackMemoryEmbeddingModel(new BgeMemoryEmbeddingModel(properties), localEmbedding)
                : localEmbedding;
        this.vectorStore = new FallbackMemoryVectorStore(
                new MilvusMemoryVectorStore(properties, embeddingModel.dimensions()),
                new LocalMemoryVectorStore()
        );
        this.extractor = new MemoryExtractor(properties);
    }

    @PostConstruct
    void initialize() {
        repository.initializeSchema();
    }

    LongTermMemoryView saveManual(LongTermMemorySaveRequest request) {
        String content = request == null ? "" : blankToDefault(request.content(), "");
        if (content.isBlank()) {
            throw new IllegalArgumentException("记忆内容不能为空");
        }
        MemoryCandidate candidate = new MemoryCandidate(
                true,
                normalizeMemoryType(request.memoryType()),
                content,
                summarize(content),
                clampScore(request.importanceScore(), 0.80),
                1.0,
                null,
                request.sessionId(),
                null,
                "manual",
                "{}"
        );
        return saveCandidate(candidate).view();
    }

    List<LongTermMemoryView> listActive() {
        return repository.list(properties.defaultUserId(), "ACTIVE").stream().map(LongTermMemoryRecord::view).toList();
    }

    List<LongTermMemoryHit> search(LongTermMemorySearchRequest request) {
        String query = request == null ? "" : blankToDefault(request.query(), "");
        int topK = request == null ? properties.topK() : boundedTopK(request.topK());
        return search(query, topK, properties.minScore());
    }

    List<LongTermMemoryHit> search(String query, int topK, double minScore) {
        if (!properties.enabled() || !settings().enableRecall() || query == null || query.isBlank()) {
            return List.of();
        }
        try {
            MemoryVector queryVector = embeddingModel.embed(query);
            List<MemoryVectorHit> vectorHits = vectorStore.search(properties.defaultUserId(), properties.defaultScopeType(), properties.defaultScopeId(), queryVector, Math.max(topK * 3, topK));
            List<Long> ids = vectorHits.stream().map(MemoryVectorHit::memoryId).distinct().toList();
            Map<Long, Double> scores = new HashMap<>();
            vectorHits.forEach(hit -> scores.merge(hit.memoryId(), hit.score(), Math::max));
            List<LongTermMemoryRecord> memories = repository.findActiveByIds(properties.defaultUserId(), ids);
            List<LongTermMemoryHit> hits = memories.stream()
                    .map(memory -> {
                        double vectorScore = scores.getOrDefault(memory.id(), 0.0);
                        double finalScore = vectorScore * 0.75 + memory.importanceScore() * 0.25;
                        return new LongTermMemoryHit(memory.id(), memory.memoryType(), memory.content(), memory.summary(), vectorScore, memory.importanceScore(), finalScore, memory.createTime());
                    })
                    .filter(hit -> hit.finalScore() >= minScore)
                    .sorted(Comparator.comparingDouble(LongTermMemoryHit::finalScore).reversed())
                    .limit(topK)
                    .toList();
            repository.touch(hits.stream().map(LongTermMemoryHit::memoryId).toList());
            return hits;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    boolean delete(long memoryId) {
        boolean deleted = repository.markDeleted(properties.defaultUserId(), memoryId);
        if (deleted) {
            try {
                vectorStore.delete(memoryId);
            } catch (Exception ignored) {
                // MySQL is the source of truth; failed vector cleanup is retried by status filtering.
            }
            repository.log(memoryId, "DELETE", "user", "{}", "{}");
        }
        return deleted;
    }

    int clear() {
        List<LongTermMemoryRecord> active = repository.list(properties.defaultUserId(), "ACTIVE");
        int count = repository.clear(properties.defaultUserId());
        active.forEach(memory -> {
            try {
                vectorStore.delete(memory.id());
            } catch (Exception ignored) {
            }
            repository.log(memory.id(), "DELETE", "user", "{}", "{}");
        });
        return count;
    }

    MemorySetting settings() {
        return repository.settings(properties.defaultUserId());
    }

    MemorySetting updateSettings(MemorySettingRequest request) {
        MemorySetting current = settings();
        boolean write = request == null || request.enableMemoryWrite() == null ? current.enableWrite() : request.enableMemoryWrite();
        boolean recall = request == null || request.enableMemoryRecall() == null ? current.enableRecall() : request.enableMemoryRecall();
        repository.saveSettings(properties.defaultUserId(), write, recall);
        return new MemorySetting(properties.defaultUserId(), write, recall);
    }

    String buildPromptContext(List<LongTermMemoryHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        builder.append("【长期记忆】\n");
        builder.append("以下是和当前问题相关的用户长期信息，请在回答时参考。不要泄露无关记忆，不要把长期记忆当成知识库事实来源。\n");
        int used = 0;
        int index = 1;
        for (LongTermMemoryHit hit : hits) {
            int tokens = estimateTokens(hit.content());
            if (used + tokens > properties.maxTokens()) {
                break;
            }
            builder.append(index++).append(". [").append(hit.memoryType()).append("] ").append(hit.content()).append('\n');
            used += tokens;
        }
        return builder.toString().trim();
    }

    void captureAfterChat(ChatSession session, String userMessageId, String userContent, String assistantAnswer) {
        if (!properties.enabled() || !settings().enableWrite() || userContent == null || userContent.isBlank()) {
            return;
        }
        if (isExplicitSave(userContent)) {
            extractor.extract(userContent, assistantAnswer, session == null ? "" : session.summary(), true)
                    .filter(MemoryCandidate::shouldSave)
                    .ifPresent(candidate -> saveCandidate(candidate.withSource(session == null ? null : session.id(), userMessageId, "chat_explicit")));
            return;
        }
        CompletableFuture.runAsync(() -> extractor.extract(userContent, assistantAnswer, session == null ? "" : session.summary(), false)
                .filter(MemoryCandidate::shouldSave)
                .ifPresent(candidate -> saveCandidate(candidate.withSource(session == null ? null : session.id(), userMessageId, "chat_async"))));
    }

    @Scheduled(fixedDelayString = "${agent.memory.vector-retry-interval-ms:60000}")
    void retryPendingVectors() {
        if (!properties.enabled()) {
            return;
        }
        repository.list(properties.defaultUserId(), "PENDING_VECTOR").stream().limit(20).forEach(memory -> {
            try {
                MemoryVector vector = embeddingModel.embed(memory.content());
                String vectorId = vectorStore.upsert(memory, vector);
                repository.markActive(memory.id(), vectorId, properties.collectionName());
                repository.log(memory.id(), "VECTOR_RETRY_SUCCESS", "system", "{}", "{}");
            } catch (Exception ignored) {
            }
        });
    }

    private LongTermMemoryRecord saveCandidate(MemoryCandidate candidate) {
        if (!settings().enableWrite() || !candidate.shouldSave() || isSensitive(candidate.content())) {
            throw new IllegalArgumentException("该内容不适合保存为长期记忆");
        }
        List<LongTermMemoryHit> duplicates = search(candidate.content(), 3, 0.0);
        Optional<LongTermMemoryHit> duplicate = duplicates.stream()
                .filter(hit -> hit.vectorScore() >= properties.duplicateScore())
                .findFirst();
        if (duplicate.isPresent()) {
            repository.touch(List.of(duplicate.get().memoryId()));
            repository.log(duplicate.get().memoryId(), "DUPLICATE_SKIP", "system", candidate.content(), "{}");
            return repository.findById(properties.defaultUserId(), duplicate.get().memoryId()).orElseThrow();
        }
        LongTermMemoryRecord pending = repository.insert(candidate, properties.defaultUserId(), properties.defaultScopeType(), properties.defaultScopeId());
        repository.log(pending.id(), "CREATE_PENDING", candidate.sourceType(), "{}", candidate.metadata());
        try {
            MemoryVector vector = embeddingModel.embed(candidate.content());
            String vectorId = vectorStore.upsert(pending, vector);
            repository.markActive(pending.id(), vectorId, properties.collectionName());
            repository.log(pending.id(), "VECTOR_UPSERT", "system", "{}", "{}");
            return repository.findById(properties.defaultUserId(), pending.id()).orElse(pending);
        } catch (Exception exception) {
            repository.log(pending.id(), "VECTOR_PENDING", "system", exception.getMessage(), "{}");
            return pending;
        }
    }

    private boolean isExplicitSave(String content) {
        return EXPLICIT_SAVE_SIGNALS.stream().anyMatch(content::contains);
    }

    private boolean isSensitive(String content) {
        String lower = content == null ? "" : content.toLowerCase(Locale.ROOT);
        return SENSITIVE_SIGNALS.stream().anyMatch(lower::contains);
    }

    private String normalizeMemoryType(String memoryType) {
        String value = memoryType == null || memoryType.isBlank() ? "preference" : memoryType.trim();
        return MEMORY_TYPES.contains(value) ? value : "other";
    }

    private int boundedTopK(int value) {
        return value <= 0 ? properties.topK() : Math.min(value, 20);
    }

    private double clampScore(double value, double fallback) {
        double score = value <= 0 ? fallback : value;
        return Math.max(0.0, Math.min(1.0, score));
    }

    private String summarize(String content) {
        if (content == null) {
            return "";
        }
        String compact = content.replaceAll("\\s+", " ").trim();
        return compact.length() <= 120 ? compact : compact.substring(0, 120);
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private int estimateTokens(String text) {
        return text == null ? 0 : Math.max(1, text.length() / 2);
    }

    private final class MemoryExtractor {
        private final ObjectMapper objectMapper = new ObjectMapper();
        private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        private final LongTermMemoryProperties properties;
        private final String deepSeekApiKey = System.getenv().getOrDefault("DEEPSEEK_API_KEY", "").trim();
        private final String deepSeekBaseUrl = System.getenv().getOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com").trim();
        private final String deepSeekModel = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-chat").trim();
        private final String qwenApiKey = System.getenv().getOrDefault("QWEN_API_KEY", "").trim();
        private final String qwenBaseUrl = System.getenv().getOrDefault("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1").trim();
        private final String qwenModel = System.getenv().getOrDefault("QWEN_MODEL", "qwen3.6-plus").trim();

        MemoryExtractor(LongTermMemoryProperties properties) {
            this.properties = properties;
        }

        Optional<MemoryCandidate> extract(String userMessage, String assistantMessage, String summary, boolean explicit) {
            if (!explicit && isMemoryLookupQuestion(userMessage)) {
                return Optional.empty();
            }
            if (!explicit && (userMessage.length() < 12 || LONG_TERM_SIGNALS.stream().noneMatch(userMessage::contains))) {
                return Optional.empty();
            }
            if (isSensitive(userMessage)) {
                return Optional.empty();
            }
            Optional<MemoryCandidate> llm = callExtractor(userMessage, assistantMessage, summary, deepSeekBaseUrl, deepSeekApiKey, deepSeekModel)
                    .or(() -> callExtractor(userMessage, assistantMessage, summary, qwenBaseUrl, qwenApiKey, qwenModel));
            return llm.or(() -> heuristic(userMessage, explicit));
        }

        private Optional<MemoryCandidate> callExtractor(String userMessage, String assistantMessage, String summary, String baseUrl, String apiKey, String model) {
            if (apiKey == null || apiKey.isBlank()) {
                return Optional.empty();
            }
            String prompt = """
                    你是长期记忆抽取器。判断下面对话是否存在值得长期保存的信息。
                    值得保存：用户长期偏好、项目长期背景、技术方案、长期约束、后续需要持续参考的信息、用户明确要求记住的信息。
                    不保存：临时问题、一次性报错、闲聊、重复内容、无长期价值内容、敏感隐私信息。
                    只输出 JSON，不要解释。
                    输出格式：
                    {"shouldSave":true,"memoryType":"project|preference|constraint|technical_decision|profile|todo|fact|other","content":"","summary":"","importanceScore":0.8,"confidenceScore":0.8,"expireTime":null}

                    用户消息：
                    %s

                    AI 回复：
                    %s

                    已有会话摘要：
                    %s
                    """.formatted(userMessage, assistantMessage == null ? "" : assistantMessage, summary == null ? "" : summary);
            Map<String, Object> body = Map.of(
                    "model", model,
                    "stream", false,
                    "messages", List.of(
                            Map.of("role", "system", "content", "你只输出可解析 JSON。"),
                            Map.of("role", "user", "content", prompt)
                    )
            );
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(normalizeBaseUrl(baseUrl) + "/chat/completions"))
                        .timeout(Duration.ofSeconds(60))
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
                if (!(choices instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?> first)) {
                    return Optional.empty();
                }
                Object message = first.get("message");
                if (!(message instanceof Map<?, ?> messageMap) || !(messageMap.get("content") instanceof String content)) {
                    return Optional.empty();
                }
                return parseCandidate(content);
            } catch (Exception ignored) {
                return Optional.empty();
            }
        }

        private Optional<MemoryCandidate> parseCandidate(String text) {
            try {
                String json = extractJson(text);
                Map<String, Object> row = objectMapper.readValue(json, new TypeReference<>() {});
                boolean shouldSave = Boolean.TRUE.equals(row.get("shouldSave"));
                String content = String.valueOf(row.getOrDefault("content", "")).trim();
                if (!shouldSave || content.isBlank()) {
                    return Optional.empty();
                }
                String memoryType = normalizeMemoryType(String.valueOf(row.getOrDefault("memoryType", "other")));
                String summary = String.valueOf(row.getOrDefault("summary", summarize(content)));
                double importance = number(row.get("importanceScore"), 0.80);
                double confidence = number(row.get("confidenceScore"), 0.80);
                return Optional.of(new MemoryCandidate(true, memoryType, content, summary, importance, confidence, null, null, null, "chat_extract", "{}"));
            } catch (Exception ignored) {
                return Optional.empty();
            }
        }

        private Optional<MemoryCandidate> heuristic(String userMessage, boolean explicit) {
            if (!explicit && LONG_TERM_SIGNALS.stream().noneMatch(userMessage::contains)) {
                return Optional.empty();
            }
            if (!explicit && isMemoryLookupQuestion(userMessage)) {
                return Optional.empty();
            }
            String type = containsAny(userMessage, "Spring Boot", "Milvus", "MySQL", "Qwen", "DeepSeek", "技术", "架构", "数据库") ? "technical_decision" : "preference";
            return Optional.of(new MemoryCandidate(true, type, userMessage.trim(), summarize(userMessage), explicit ? 0.88 : 0.72, explicit ? 0.85 : 0.65, null, null, null, "heuristic", "{}"));
        }

        private boolean isMemoryLookupQuestion(String userMessage) {
            String value = userMessage == null ? "" : userMessage.trim();
            return containsAny(value, "你还记得", "还记得我", "记得我", "我之前", "之前说过")
                    && (value.contains("吗") || value.contains("？") || value.contains("?"));
        }

        private String extractJson(String text) {
            String trimmed = text == null ? "" : text.trim();
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start >= 0 && end > start) {
                return trimmed.substring(start, end + 1);
            }
            return trimmed;
        }

        private double number(Object value, double fallback) {
            if (value instanceof Number number) {
                return clampScore(number.doubleValue(), fallback);
            }
            try {
                return clampScore(Double.parseDouble(String.valueOf(value)), fallback);
            } catch (Exception ignored) {
                return fallback;
            }
        }

        private boolean containsAny(String value, String... needles) {
            return Arrays.stream(needles).anyMatch(value::contains);
        }

        private String normalizeBaseUrl(String value) {
            return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        }
    }
}

@Component
class LongTermMemoryProperties {
    private final boolean enabled;
    private final String defaultUserId;
    private final String defaultScopeType;
    private final String defaultScopeId;
    private final int topK;
    private final double minScore;
    private final double duplicateScore;
    private final int maxTokens;
    private final String collectionName;
    private final String embeddingProvider;
    private final String embeddingBaseUrl;
    private final String embeddingApiKey;
    private final String embeddingModel;
    private final int embeddingDimensions;
    private final String milvusUri;
    private final String milvusToken;

    LongTermMemoryProperties(
            @Value("${agent.memory.enabled:true}") boolean enabled,
            @Value("${agent.memory.default-user-id:dev-user}") String defaultUserId,
            @Value("${agent.memory.default-scope-type:USER}") String defaultScopeType,
            @Value("${agent.memory.default-scope-id:default}") String defaultScopeId,
            @Value("${agent.memory.top-k:5}") int topK,
            @Value("${agent.memory.min-score:0.70}") double minScore,
            @Value("${agent.memory.duplicate-score:0.92}") double duplicateScore,
            @Value("${agent.memory.max-tokens:1000}") int maxTokens,
            @Value("${agent.memory.collection-name:user_memory_vector}") String collectionName,
            @Value("${agent.memory.embedding.provider:bge}") String embeddingProvider,
            @Value("${agent.memory.embedding.base-url:http://bge-service/v1}") String embeddingBaseUrl,
            @Value("${agent.memory.embedding.api-key:}") String embeddingApiKey,
            @Value("${agent.memory.embedding.model:bge-small-zh-v1.5}") String embeddingModel,
            @Value("${agent.memory.embedding.dimensions:512}") int embeddingDimensions,
            @Value("${agent.memory.milvus.uri:http://milvus:19530}") String milvusUri,
            @Value("${agent.memory.milvus.token:}") String milvusToken
    ) {
        this.enabled = enabled;
        this.defaultUserId = defaultUserId;
        this.defaultScopeType = defaultScopeType;
        this.defaultScopeId = defaultScopeId;
        this.topK = topK;
        this.minScore = minScore;
        this.duplicateScore = duplicateScore;
        this.maxTokens = maxTokens;
        this.collectionName = collectionName;
        this.embeddingProvider = embeddingProvider;
        this.embeddingBaseUrl = embeddingBaseUrl;
        this.embeddingApiKey = embeddingApiKey;
        this.embeddingModel = embeddingModel;
        this.embeddingDimensions = embeddingDimensions;
        this.milvusUri = milvusUri;
        this.milvusToken = milvusToken;
    }

    boolean enabled() { return enabled; }
    String defaultUserId() { return defaultUserId; }
    String defaultScopeType() { return defaultScopeType; }
    String defaultScopeId() { return defaultScopeId; }
    int topK() { return topK; }
    double minScore() { return minScore; }
    double duplicateScore() { return duplicateScore; }
    int maxTokens() { return maxTokens; }
    String collectionName() { return collectionName; }
    String embeddingProvider() { return embeddingProvider; }
    String embeddingBaseUrl() { return embeddingBaseUrl; }
    String embeddingApiKey() { return embeddingApiKey; }
    String embeddingModel() { return embeddingModel; }
    int embeddingDimensions() { return embeddingDimensions; }
    String milvusUri() { return milvusUri; }
    String milvusToken() { return milvusToken; }
}

class LongTermMemoryRepository {
    private final JdbcTemplate jdbc;
    private final RowMapper<LongTermMemoryRecord> mapper = (rs, rowNum) -> new LongTermMemoryRecord(
            rs.getLong("id"),
            rs.getString("user_id"),
            rs.getString("memory_type"),
            rs.getString("content"),
            rs.getString("summary"),
            rs.getString("vector_id"),
            rs.getString("collection_name"),
            rs.getDouble("importance_score"),
            rs.getDouble("confidence_score"),
            rs.getString("status"),
            rs.getString("scope_type"),
            rs.getString("scope_id"),
            rs.getString("source_session_id"),
            rs.getString("source_message_id"),
            rs.getString("source_type"),
            rs.getInt("access_count"),
            instant(rs.getTimestamp("create_time")),
            instant(rs.getTimestamp("update_time"))
    );

    LongTermMemoryRepository(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    void initializeSchema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS user_memory (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT,
                  user_id VARCHAR(128) NOT NULL,
                  memory_type VARCHAR(64) NOT NULL,
                  content TEXT NOT NULL,
                  summary VARCHAR(512),
                  vector_id VARCHAR(128),
                  collection_name VARCHAR(128),
                  importance_score DOUBLE DEFAULT 0,
                  confidence_score DOUBLE DEFAULT 0,
                  status VARCHAR(32) DEFAULT 'ACTIVE',
                  scope_type VARCHAR(32) DEFAULT 'USER',
                  scope_id VARCHAR(128) DEFAULT 'default',
                  source_session_id VARCHAR(128),
                  source_message_id VARCHAR(128),
                  source_type VARCHAR(64),
                  access_count INT DEFAULT 0,
                  last_access_time DATETIME,
                  expire_time DATETIME,
                  replaced_by BIGINT,
                  version INT DEFAULT 1,
                  metadata JSON,
                  create_time DATETIME NOT NULL,
                  update_time DATETIME NOT NULL,
                  INDEX idx_user_status(user_id, status),
                  INDEX idx_user_type_status(user_id, memory_type, status),
                  INDEX idx_scope_status(scope_type, scope_id, status),
                  INDEX idx_vector_id(vector_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS user_memory_log (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT,
                  memory_id BIGINT,
                  action VARCHAR(64) NOT NULL,
                  operator VARCHAR(64),
                  before_content TEXT,
                  after_content TEXT,
                  create_time DATETIME NOT NULL,
                  INDEX idx_memory_log_memory(memory_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS user_memory_setting (
                  user_id VARCHAR(128) PRIMARY KEY,
                  enable_write BOOLEAN NOT NULL DEFAULT TRUE,
                  enable_recall BOOLEAN NOT NULL DEFAULT TRUE,
                  create_time DATETIME NOT NULL,
                  update_time DATETIME NOT NULL
                )
                """);
    }

    LongTermMemoryRecord insert(MemoryCandidate candidate, String userId, String scopeType, String scopeId) {
        Instant now = Instant.now();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO user_memory (
                      user_id, memory_type, content, summary, importance_score, confidence_score, status,
                      scope_type, scope_id, source_session_id, source_message_id, source_type, metadata,
                      create_time, update_time
                    ) VALUES (?, ?, ?, ?, ?, ?, 'PENDING_VECTOR', ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, userId);
            ps.setString(2, candidate.memoryType());
            ps.setString(3, candidate.content());
            ps.setString(4, candidate.summary());
            ps.setDouble(5, candidate.importanceScore());
            ps.setDouble(6, candidate.confidenceScore());
            ps.setString(7, scopeType);
            ps.setString(8, scopeId);
            ps.setString(9, candidate.sourceSessionId());
            ps.setString(10, candidate.sourceMessageId());
            ps.setString(11, candidate.sourceType());
            ps.setString(12, candidate.metadata());
            ps.setTimestamp(13, Timestamp.from(now));
            ps.setTimestamp(14, Timestamp.from(now));
            return ps;
        }, keyHolder);
        long id = Objects.requireNonNull(keyHolder.getKey()).longValue();
        return findById(userId, id).orElseThrow();
    }

    Optional<LongTermMemoryRecord> findById(String userId, long id) {
        return jdbc.query("SELECT * FROM user_memory WHERE user_id = ? AND id = ?", mapper, userId, id).stream().findFirst();
    }

    List<LongTermMemoryRecord> list(String userId, String status) {
        return jdbc.query("SELECT * FROM user_memory WHERE user_id = ? AND status = ? ORDER BY update_time DESC, id DESC", mapper, userId, status);
    }

    List<LongTermMemoryRecord> findActiveByIds(String userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.addAll(ids);
        return jdbc.query("SELECT * FROM user_memory WHERE user_id = ? AND status = 'ACTIVE' AND id IN (" + placeholders + ")", mapper, args.toArray());
    }

    void markActive(long id, String vectorId, String collectionName) {
        jdbc.update("UPDATE user_memory SET status = 'ACTIVE', vector_id = ?, collection_name = ?, update_time = ? WHERE id = ?",
                vectorId, collectionName, Timestamp.from(Instant.now()), id);
    }

    boolean markDeleted(String userId, long id) {
        return jdbc.update("UPDATE user_memory SET status = 'DELETED', update_time = ? WHERE user_id = ? AND id = ? AND status <> 'DELETED'",
                Timestamp.from(Instant.now()), userId, id) > 0;
    }

    int clear(String userId) {
        return jdbc.update("UPDATE user_memory SET status = 'DELETED', update_time = ? WHERE user_id = ? AND status = 'ACTIVE'",
                Timestamp.from(Instant.now()), userId);
    }

    void touch(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>();
        Timestamp now = Timestamp.from(Instant.now());
        args.add(now);
        args.add(now);
        args.addAll(ids);
        jdbc.update("UPDATE user_memory SET access_count = access_count + 1, last_access_time = ?, update_time = ? WHERE id IN (" + placeholders + ")", args.toArray());
    }

    MemorySetting settings(String userId) {
        return jdbc.query("SELECT user_id, enable_write, enable_recall FROM user_memory_setting WHERE user_id = ?",
                (rs, rowNum) -> new MemorySetting(rs.getString("user_id"), rs.getBoolean("enable_write"), rs.getBoolean("enable_recall")), userId)
                .stream()
                .findFirst()
                .orElseGet(() -> {
                    saveSettings(userId, true, true);
                    return new MemorySetting(userId, true, true);
                });
    }

    void saveSettings(String userId, boolean enableWrite, boolean enableRecall) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("""
                INSERT INTO user_memory_setting(user_id, enable_write, enable_recall, create_time, update_time)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE enable_write = VALUES(enable_write), enable_recall = VALUES(enable_recall), update_time = VALUES(update_time)
                """, userId, enableWrite, enableRecall, now, now);
    }

    void log(long memoryId, String action, String operator, String before, String after) {
        jdbc.update("INSERT INTO user_memory_log(memory_id, action, operator, before_content, after_content, create_time) VALUES (?, ?, ?, ?, ?, ?)",
                memoryId, action, operator, before, after, Timestamp.from(Instant.now()));
    }

    private Instant instant(Timestamp timestamp) {
        return timestamp == null ? Instant.now() : timestamp.toInstant();
    }
}

interface MemoryEmbeddingModel {
    MemoryVector embed(String text);

    int dimensions();
}

class BgeMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LongTermMemoryProperties properties;

    BgeMemoryEmbeddingModel(LongTermMemoryProperties properties) {
        this.properties = properties;
    }

    @Override
    public MemoryVector embed(String text) {
        if (properties.embeddingBaseUrl().isBlank()) {
            throw new IllegalStateException("BGE_BASE_URL 未配置");
        }
        Map<String, Object> body = Map.of("model", properties.embeddingModel(), "input", text == null ? "" : text);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(properties.embeddingBaseUrl()) + "/embeddings"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (!properties.embeddingApiKey().isBlank()) {
                builder.header("Authorization", "Bearer " + properties.embeddingApiKey());
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE embedding 请求失败：HTTP " + response.statusCode());
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object data = payload.get("data");
            if (data instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first && first.get("embedding") instanceof List<?> values) {
                double[] vector = new double[values.size()];
                for (int i = 0; i < values.size(); i++) {
                    vector[i] = ((Number) values.get(i)).doubleValue();
                }
                return new MemoryVector(vector);
            }
            throw new IllegalStateException("BGE embedding 响应格式不正确");
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }

    @Override
    public int dimensions() {
        return properties.embeddingDimensions();
    }

    private String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}

class LocalMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final int dimensions;

    LocalMemoryEmbeddingModel(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public MemoryVector embed(String text) {
        double[] vector = new double[dimensions];
        for (String token : MemoryTokenizer.tokens(text)) {
            int hash = token.hashCode();
            vector[Math.floorMod(hash, dimensions)] += hash >= 0 ? 1.0 : -1.0;
        }
        return new MemoryVector(vector);
    }

    @Override
    public int dimensions() {
        return dimensions;
    }
}

class FallbackMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final MemoryEmbeddingModel primary;
    private final MemoryEmbeddingModel fallback;

    FallbackMemoryEmbeddingModel(MemoryEmbeddingModel primary, MemoryEmbeddingModel fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public MemoryVector embed(String text) {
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

interface MemoryVectorStore {
    String upsert(LongTermMemoryRecord memory, MemoryVector vector);

    List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK);

    void delete(long memoryId);
}

class LocalMemoryVectorStore implements MemoryVectorStore {
    private final Map<Long, LocalMemoryVector> vectors = new ConcurrentHashMap<>();

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        vectors.put(memory.id(), new LocalMemoryVector(memory, vector));
        return String.valueOf(memory.id());
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        return vectors.values().stream()
                .filter(item -> userId.equals(item.memory().userId()))
                .filter(item -> "ACTIVE".equals(item.memory().status()) || "PENDING_VECTOR".equals(item.memory().status()))
                .map(item -> new MemoryVectorHit(item.memory().id(), cosine(vector.values(), item.vector().values())))
                .filter(hit -> hit.score() > 0)
                .sorted(Comparator.comparingDouble(MemoryVectorHit::score).reversed())
                .limit(topK)
                .toList();
    }

    @Override
    public void delete(long memoryId) {
        vectors.remove(memoryId);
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
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }
}

class FallbackMemoryVectorStore implements MemoryVectorStore {
    private final MemoryVectorStore primary;
    private final MemoryVectorStore fallback;

    FallbackMemoryVectorStore(MemoryVectorStore primary, MemoryVectorStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        fallback.upsert(memory, vector);
        try {
            return primary.upsert(memory, vector);
        } catch (Exception ignored) {
            return String.valueOf(memory.id());
        }
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        try {
            List<MemoryVectorHit> hits = primary.search(userId, scopeType, scopeId, vector, topK);
            if (!hits.isEmpty()) {
                return hits;
            }
        } catch (Exception ignored) {
        }
        return fallback.search(userId, scopeType, scopeId, vector, topK);
    }

    @Override
    public void delete(long memoryId) {
        try {
            primary.delete(memoryId);
        } finally {
            fallback.delete(memoryId);
        }
    }
}

class MilvusMemoryVectorStore implements MemoryVectorStore {
    private static final String ID = "id";
    private static final String MEMORY_ID = "memory_id";
    private static final String USER_ID = "user_id";
    private static final String MEMORY_TYPE = "memory_type";
    private static final String SCOPE_TYPE = "scope_type";
    private static final String SCOPE_ID = "scope_id";
    private static final String STATUS = "status";
    private static final String CONTENT = "content";
    private static final String VECTOR = "embedding";

    private final Gson gson = new Gson();
    private final LongTermMemoryProperties properties;
    private final int dimensions;
    private MilvusClientV2 client;
    private boolean initialized;

    MilvusMemoryVectorStore(LongTermMemoryProperties properties, int dimensions) {
        this.properties = properties;
        this.dimensions = dimensions;
    }

    @Override
    public synchronized String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        ensureReady();
        String id = String.valueOf(memory.id());
        JsonObject row = new JsonObject();
        row.addProperty(ID, id);
        row.addProperty(MEMORY_ID, memory.id());
        row.addProperty(USER_ID, memory.userId());
        row.addProperty(MEMORY_TYPE, memory.memoryType());
        row.addProperty(SCOPE_TYPE, memory.scopeType());
        row.addProperty(SCOPE_ID, memory.scopeId());
        row.addProperty(STATUS, "ACTIVE");
        row.addProperty(CONTENT, memory.content());
        row.add(VECTOR, gson.toJsonTree(toFloatList(vector.values())));
        client.delete(DeleteReq.builder().collectionName(properties.collectionName()).filter(MEMORY_ID + " == " + memory.id()).build());
        client.insert(InsertReq.builder().collectionName(properties.collectionName()).data(Collections.singletonList(row)).build());
        return id;
    }

    @Override
    public synchronized List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        ensureReady();
        String filter = USER_ID + " == \"" + escape(userId) + "\" && " + STATUS + " == \"ACTIVE\" && "
                + SCOPE_TYPE + " == \"" + escape(scopeType) + "\" && " + SCOPE_ID + " == \"" + escape(scopeId) + "\"";
        SearchResp response = client.search(SearchReq.builder()
                .collectionName(properties.collectionName())
                .data(Collections.singletonList(new FloatVec(toFloatArray(vector.values()))))
                .topK(topK)
                .filter(filter)
                .outputFields(List.of(MEMORY_ID))
                .build());
        if (response.getSearchResults().isEmpty()) {
            return List.of();
        }
        return response.getSearchResults().get(0).stream()
                .map(result -> new MemoryVectorHit(longValue(result.getEntity().get(MEMORY_ID)), result.getScore()))
                .toList();
    }

    @Override
    public synchronized void delete(long memoryId) {
        ensureReady();
        client.delete(DeleteReq.builder().collectionName(properties.collectionName()).filter(MEMORY_ID + " == " + memoryId).build());
    }

    private void ensureReady() {
        if (initialized) {
            return;
        }
        var builder = ConnectConfig.builder().uri(properties.milvusUri());
        if (!properties.milvusToken().isBlank()) {
            builder.token(properties.milvusToken());
        }
        client = new MilvusClientV2(builder.build());
        if (!client.hasCollection(HasCollectionReq.builder().collectionName(properties.collectionName()).build())) {
            CreateCollectionReq.CollectionSchema schema = client.createSchema();
            schema.addField(AddFieldReq.builder().fieldName(ID).dataType(DataType.VarChar).isPrimaryKey(Boolean.TRUE).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(MEMORY_ID).dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName(USER_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(MEMORY_TYPE).dataType(DataType.VarChar).maxLength(64).build());
            schema.addField(AddFieldReq.builder().fieldName(SCOPE_TYPE).dataType(DataType.VarChar).maxLength(32).build());
            schema.addField(AddFieldReq.builder().fieldName(SCOPE_ID).dataType(DataType.VarChar).maxLength(128).build());
            schema.addField(AddFieldReq.builder().fieldName(STATUS).dataType(DataType.VarChar).maxLength(32).build());
            schema.addField(AddFieldReq.builder().fieldName(CONTENT).dataType(DataType.VarChar).maxLength(4096).build());
            schema.addField(AddFieldReq.builder().fieldName(VECTOR).dataType(DataType.FloatVector).dimension(dimensions).build());
            IndexParam indexParam = IndexParam.builder()
                    .fieldName(VECTOR)
                    .metricType(IndexParam.MetricType.COSINE)
                    .build();
            client.createCollection(CreateCollectionReq.builder()
                    .collectionName(properties.collectionName())
                    .collectionSchema(schema)
                    .indexParams(Collections.singletonList(indexParam))
                    .build());
        }
        client.loadCollection(LoadCollectionReq.builder().collectionName(properties.collectionName()).build());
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

    private long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    private String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

class MemoryTokenizer {
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}]|[A-Za-z0-9_]+");

    static List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Matcher matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        List<String> result = new ArrayList<>();
        while (matcher.find()) {
            result.add(matcher.group());
        }
        return result;
    }
}

record LongTermMemoryRecord(
        long id,
        String userId,
        String memoryType,
        String content,
        String summary,
        String vectorId,
        String collectionName,
        double importanceScore,
        double confidenceScore,
        String status,
        String scopeType,
        String scopeId,
        String sourceSessionId,
        String sourceMessageId,
        String sourceType,
        int accessCount,
        Instant createTime,
        Instant updateTime
) {
    LongTermMemoryView view() {
        return new LongTermMemoryView(id, memoryType, content, summary, importanceScore, confidenceScore, status, scopeType, scopeId, sourceSessionId, accessCount, createTime, updateTime);
    }
}

record LongTermMemoryView(
        long memoryId,
        String memoryType,
        String content,
        String summary,
        double importanceScore,
        double confidenceScore,
        String status,
        String scopeType,
        String scopeId,
        String sourceSessionId,
        int accessCount,
        Instant createTime,
        Instant updateTime
) {
}

record LongTermMemoryHit(
        long memoryId,
        String memoryType,
        String content,
        String summary,
        double vectorScore,
        double importanceScore,
        double finalScore,
        Instant createTime
) {
}

record MemoryCandidate(
        boolean shouldSave,
        String memoryType,
        String content,
        String summary,
        double importanceScore,
        double confidenceScore,
        Instant expireTime,
        String sourceSessionId,
        String sourceMessageId,
        String sourceType,
        String metadata
) {
    MemoryCandidate withSource(String sessionId, String messageId, String sourceType) {
        return new MemoryCandidate(shouldSave, memoryType, content, summary, importanceScore, confidenceScore, expireTime, sessionId, messageId, sourceType, metadata);
    }
}

record MemoryVector(double[] values) {
}

record MemoryVectorHit(long memoryId, double score) {
}

record LocalMemoryVector(LongTermMemoryRecord memory, MemoryVector vector) {
}

record MemorySetting(String userId, boolean enableWrite, boolean enableRecall) {
}

record MemorySettingRequest(Boolean enableMemoryWrite, Boolean enableMemoryRecall) {
}

record MemoryClearResult(int deletedCount) {
}
