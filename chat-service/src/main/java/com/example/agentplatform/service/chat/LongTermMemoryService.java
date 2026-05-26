package com.example.agentplatform.service.chat;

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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.time.Duration;

import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Component
/**
 * 长期记忆主服务，负责手动保存、向量召回、会话后抽取和过期清理。
 * 抽取结果需要经过类型、敏感词和置信度过滤，避免把一次性对话噪声写成长期事实。
 */

public class LongTermMemoryService {
    private static final Logger log = LoggerFactory.getLogger(LongTermMemoryService.class);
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
    private final MemoryRedisCache redisCache;
    private final Executor memoryExecutor;

    @Autowired
    public LongTermMemoryService(LongTermMemoryMapper mapper, LongTermMemoryProperties properties, MemoryRedisCache redisCache,
                                 @Qualifier(LongTermMemoryAsyncConfig.MEMORY_EXTRACTOR_EXECUTOR) Executor memoryExecutor) {
        this(mapper, properties, redisCache, memoryExecutor, defaultEmbeddingModel(properties), defaultVectorStore(properties));
    }

    public LongTermMemoryService(LongTermMemoryMapper mapper, LongTermMemoryProperties properties, MemoryRedisCache redisCache,
                                 Executor memoryExecutor, MemoryEmbeddingModel embeddingModel, MemoryVectorStore vectorStore) {
        this.properties = properties;
        this.redisCache = redisCache;
        this.repository = new LongTermMemoryRepository(mapper);
        this.memoryExecutor = memoryExecutor;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.extractor = new MemoryExtractor(properties);
    }

    private static MemoryEmbeddingModel defaultEmbeddingModel(LongTermMemoryProperties properties) {
        MemoryEmbeddingModel localEmbedding = new LocalMemoryEmbeddingModel(properties.embeddingDimensions());
        return "bge".equalsIgnoreCase(properties.embeddingProvider())
                ? new FallbackMemoryEmbeddingModel(new BgeMemoryEmbeddingModel(properties), localEmbedding)
                : localEmbedding;
    }

    private static MemoryVectorStore defaultVectorStore(LongTermMemoryProperties properties) {
        MemoryEmbeddingModel embeddingModel = defaultEmbeddingModel(properties);
        return new FallbackMemoryVectorStore(
                new MilvusMemoryVectorStore(properties, embeddingModel.dimensions()),
                new LocalMemoryVectorStore()
        );
    }

    @PostConstruct
    public void initialize() {
        repository.initializeSchema();
    }

    public LongTermMemoryView saveManual(LongTermMemorySaveRequest request) {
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

    public List<LongTermMemoryView> listActive() {
        return repository.list(properties.defaultUserId(), "ACTIVE").stream().map(LongTermMemoryRecord::view).toList();
    }

    public List<LongTermMemoryHit> search(LongTermMemorySearchRequest request) {
        String query = request == null ? "" : blankToDefault(request.query(), "");
        int topK = request == null ? properties.topK() : boundedTopK(request.topK());
        return search(query, topK, properties.minScore());
    }

    public List<LongTermMemoryHit> search(String query, int topK, double minScore) {
        if (!properties.enabled() || !settings().enableRecall() || query == null || query.isBlank()) {
            return List.of();
        }
        Optional<List<LongTermMemoryHit>> cached = redisCache.get(properties.defaultUserId(), query, topK, minScore, properties.defaultScopeType(), properties.defaultScopeId());
        if (cached.isPresent()) {
            return cached.get();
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
            redisCache.put(properties.defaultUserId(), query, topK, minScore, properties.defaultScopeType(), properties.defaultScopeId(), hits);
            return hits;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public boolean delete(long memoryId) {
        boolean deleted = repository.markDeleted(properties.defaultUserId(), memoryId);
        if (deleted) {
            try {
                vectorStore.delete(memoryId);
            } catch (Exception ignored) {
                // MySQL is the source of truth; failed vector cleanup is retried by status filtering.
            }
            repository.log(memoryId, "DELETE", "user", "{}", "{}");
            redisCache.incrementVersion(properties.defaultUserId());
        }
        return deleted;
    }

    public int clear() {
        List<LongTermMemoryRecord> active = repository.list(properties.defaultUserId(), "ACTIVE");
        int count = repository.clear(properties.defaultUserId());
        active.forEach(memory -> {
            try {
                vectorStore.delete(memory.id());
            } catch (Exception ignored) {
            }
            repository.log(memory.id(), "DELETE", "user", "{}", "{}");
        });
        if (count > 0) {
            redisCache.incrementVersion(properties.defaultUserId());
        }
        return count;
    }

    public MemorySetting settings() {
        return repository.settings(properties.defaultUserId());
    }

    public MemorySetting updateSettings(MemorySettingRequest request) {
        MemorySetting current = settings();
        boolean write = request == null || request.enableMemoryWrite() == null ? current.enableWrite() : request.enableMemoryWrite();
        boolean recall = request == null || request.enableMemoryRecall() == null ? current.enableRecall() : request.enableMemoryRecall();
        repository.saveSettings(properties.defaultUserId(), write, recall);
        return new MemorySetting(properties.defaultUserId(), write, recall);
    }

    public String buildPromptContext(List<LongTermMemoryHit> hits) {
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

    public void captureAfterChat(ChatSession session, String userMessageId, String userContent, String assistantAnswer) {
        if (!properties.enabled() || !settings().enableWrite() || userContent == null || userContent.isBlank()) {
            return;
        }
        if (isExplicitSave(userContent)) {
            try {
                extractor.extract(userContent, assistantAnswer, session == null ? "" : session.summary(), true)
                        .filter(MemoryCandidate::shouldSave)
                        .ifPresent(candidate -> {
                            LongTermMemoryRecord pending = saveCandidatePending(candidate.withSource(session == null ? null : session.id(), userMessageId, "chat_explicit"));
                            if ("PENDING_VECTOR".equals(pending.status())) {
                                submitAsync("explicit-vectorize", () -> vectorizePending(pending));
                            }
                        });
            } catch (Exception exception) {
                log.warn("Explicit long-term memory extraction failed: {}", summarizeException(exception));
            }
            return;
        }
        submitAsync("auto-extract", () -> {
            try {
                extractor.extract(userContent, assistantAnswer, session == null ? "" : session.summary(), false)
                        .filter(MemoryCandidate::shouldSave)
                        .ifPresent(candidate -> saveCandidate(candidate.withSource(session == null ? null : session.id(), userMessageId, "chat_async")));
            } catch (Exception exception) {
                log.warn("Async long-term memory extraction failed: {}", summarizeException(exception));
            }
        });
    }

    @Scheduled(fixedDelayString = "${agent.memory.vector-retry-interval-ms:60000}")
    public void retryPendingVectors() {
        if (!properties.enabled()) {
            return;
        }
        repository.list(properties.defaultUserId(), "PENDING_VECTOR").stream().limit(20).forEach(memory -> {
            try {
                MemoryVector vector = embeddingModel.embed(memory.content());
                String vectorId = vectorStore.upsert(memory, vector);
                repository.markActive(memory.id(), vectorId, properties.collectionName());
                repository.log(memory.id(), "VECTOR_RETRY_SUCCESS", "system", "{}", "{}");
            } catch (Exception exception) {
                log.warn("Retry pending memory vector failed, memoryId={}, error={}", memory.id(), summarizeException(exception));
            }
        });
    }

    private LongTermMemoryRecord saveCandidate(MemoryCandidate candidate) {
        LongTermMemoryRecord pending = saveCandidatePending(candidate);
        if (!"PENDING_VECTOR".equals(pending.status())) {
            return pending;
        }
        return vectorizePending(pending);
    }

    private LongTermMemoryRecord saveCandidatePending(MemoryCandidate candidate) {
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
        redisCache.incrementVersion(properties.defaultUserId());
        return pending;
    }

    private LongTermMemoryRecord vectorizePending(LongTermMemoryRecord pending) {
        try {
            MemoryVector vector = embeddingModel.embed(pending.content());
            String vectorId = vectorStore.upsert(pending, vector);
            repository.markActive(pending.id(), vectorId, properties.collectionName());
            repository.log(pending.id(), "VECTOR_UPSERT", "system", "{}", "{}");
            redisCache.incrementVersion(properties.defaultUserId());
            return repository.findById(properties.defaultUserId(), pending.id()).orElse(pending);
        } catch (Exception exception) {
            repository.log(pending.id(), "VECTOR_PENDING", "system", summarizeException(exception), "{}");
            redisCache.incrementVersion(properties.defaultUserId());
            log.warn("Long-term memory vectorization pending, memoryId={}, error={}", pending.id(), summarizeException(exception));
            return pending;
        }
    }

    private void submitAsync(String taskName, Runnable task) {
        try {
            memoryExecutor.execute(() -> {
                try {
                    task.run();
                } catch (Exception exception) {
                    log.warn("Long-term memory async task failed, task={}, error={}", taskName, summarizeException(exception));
                }
            });
        } catch (RejectedExecutionException exception) {
            log.warn("Long-term memory async task rejected, task={}, error={}", taskName, summarizeException(exception));
        } catch (Exception exception) {
            log.warn("Long-term memory async task submit failed, task={}, error={}", taskName, summarizeException(exception));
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

    private String summarizeException(Exception exception) {
        if (exception == null) {
            return "";
        }
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            message = exception.getClass().getSimpleName();
        }
        return message.length() <= 200 ? message : message.substring(0, 200);
    }

    private final class MemoryExtractor {
        private final ObjectMapper objectMapper = new ObjectMapper();
        private final HttpClient httpClient;
        private final LongTermMemoryProperties properties;

        MemoryExtractor(LongTermMemoryProperties properties) {
            this.properties = properties;
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(Math.max(1, properties.extractor().connectTimeoutSeconds())))
                    .build();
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
            if (!properties.extractor().enabled()) {
                return heuristic(userMessage, explicit);
            }
            Optional<MemoryCandidate> llm = callProvider(provider(properties.extractor().primaryProvider()), userMessage, assistantMessage, summary)
                    .or(() -> callProvider(provider(properties.extractor().fallbackProvider()), userMessage, assistantMessage, summary));
            return llm.or(() -> heuristic(userMessage, explicit));
        }

        private Optional<MemoryCandidate> callProvider(ProviderConfig provider, String userMessage, String assistantMessage, String summary) {
            if (provider == null || provider.apiKey() == null || provider.apiKey().isBlank()) {
                return Optional.empty();
            }
            return callExtractor(provider.name(), userMessage, assistantMessage, summary, provider.baseUrl(), provider.apiKey(), provider.model());
        }

        private Optional<MemoryCandidate> callExtractor(String provider, String userMessage, String assistantMessage, String summary, String baseUrl, String apiKey, String model) {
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
                        .timeout(Duration.ofSeconds(Math.max(1, properties.extractor().readTimeoutSeconds())))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    log.warn("Memory extractor provider failed, provider={}, status={}", provider, response.statusCode());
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
            } catch (Exception exception) {
                log.warn("Memory extractor provider failed, provider={}, error={}", provider, summarizeException(exception));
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
            } catch (Exception exception) {
                log.warn("Memory extractor parse failed: {}", summarizeException(exception));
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
            String baseUrl = value == null || value.isBlank() ? "" : value.trim();
            return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        }

        private ProviderConfig provider(String name) {
            String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "deepseek" -> providerConfig("deepseek", properties.extractor().deepseek());
                case "qwen" -> providerConfig("qwen", properties.extractor().qwen());
                default -> null;
            };
        }

        private ProviderConfig providerConfig(String name, LongTermMemoryProperties.Provider provider) {
            return new ProviderConfig(name, provider.baseUrl(), provider.apiKey(), provider.model());
        }
    }

    private record ProviderConfig(String name, String baseUrl, String apiKey, String model) {
    }
}
