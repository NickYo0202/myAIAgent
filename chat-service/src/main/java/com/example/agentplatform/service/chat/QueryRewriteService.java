package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.ChatMessage;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class QueryRewriteService {
    private static final List<String> CONTEXT_SIGNALS = List.of(
            "他", "她", "它", "这个", "那个", "这些", "那些", "继续", "还有", "上面", "前面", "刚才", "刚刚", "之前", "呢"
    );
    private static final List<String> INTENT_WORDS = List.of(
            "风险", "怎么", "如何", "为什么", "多少", "几个", "哪些", "介绍", "继续", "配置", "处理", "原因", "方案"
    );
    private static final Pattern LATIN_TOKEN = Pattern.compile("[A-Za-z][A-Za-z0-9_+.#-]{1,}");

    private final QueryRewriteProperties properties;
    private final QueryRewriteLlmClient llmClient;
    private final QueryRewriteMetrics metrics;

    public QueryRewriteService(QueryRewriteProperties properties, QueryRewriteLlmClient llmClient, QueryRewriteMetrics metrics) {
        this.properties = properties;
        this.llmClient = llmClient;
        this.metrics = metrics;
    }

    public String rewrite(String userQuery, List<ChatMessage> recentMessages, String summary) {
        return rewriteDetailed(userQuery, recentMessages, summary).rewrittenQuery();
    }

    public QueryRewriteResult rewriteDetailed(String userQuery, List<ChatMessage> recentMessages, String summary) {
        Instant start = Instant.now();
        boolean llmFailed = false;
        String query = userQuery == null ? "" : userQuery.trim();
        QueryRewriteResult result;
        if (query.isBlank()) {
            result = result(query, "", false, "skipped", 1.0, "empty query", start);
        } else if (!needsRewrite(query)) {
            result = result(query, query, false, "skipped", 1.0, "standalone query", start);
        } else {
            Optional<QueryRewriteResult> llm = Optional.empty();
            if (properties.enabled()) {
                llm = callProvider(properties.primaryProvider(), query, recentMessages, summary, start)
                        .or(() -> callProvider(properties.fallbackProvider(), query, recentMessages, summary, start));
                llmFailed = llm.isEmpty();
            }
            result = llm.orElseGet(() -> fallback(query, recentMessages, summary, start));
        }
        metrics.recordRewrite(result, llmFailed);
        return result;
    }

    private Optional<QueryRewriteResult> callProvider(String provider, String query, List<ChatMessage> recentMessages, String summary, Instant start) {
        String normalizedProvider = normalizeProvider(provider);
        if (normalizedProvider.isBlank()) {
            return Optional.empty();
        }
        return llmClient.rewrite(normalizedProvider, query, limitedHistory(recentMessages), summary)
                .filter(model -> isSafeRewrite(query, model.rewrittenQuery(), recentMessages, summary))
                .map(model -> {
                    String rewritten = model.changed() ? model.rewrittenQuery().trim() : query;
                    return result(query, rewritten, model.changed() && !rewritten.equals(query), "llm:" + normalizedProvider,
                            clamp(model.confidence()), blankToDefault(model.reason(), "llm rewrite"), start);
                });
    }

    private QueryRewriteResult fallback(String query, List<ChatMessage> recentMessages, String summary, Instant start) {
        String rewritten = ruleRewrite(query, recentMessages, summary);
        if (rewritten.equals(query)) {
            return result(query, query, false, "fallback:original", 0.0, "unsafe or missing context", start);
        }
        return result(query, rewritten, true, "fallback:rule", 0.55, "rule rewrite", start);
    }

    private String ruleRewrite(String query, List<ChatMessage> recentMessages, String summary) {
        String topic = latestTopic(limitedHistory(recentMessages));
        if (topic.isBlank()) {
            topic = summary == null ? "" : summary.trim();
        }
        if (topic.isBlank()) {
            return query;
        }
        String rewritten = trim(topic, Math.min(120, properties.maxRewrittenLength())) + "。当前追问：" + query;
        return rewritten.length() > properties.maxRewrittenLength() ? query : rewritten;
    }

    private boolean needsRewrite(String query) {
        if (isStandaloneKnowledgeQuestion(query) || isCompleteQuestion(query)) {
            return false;
        }
        return CONTEXT_SIGNALS.stream().anyMatch(query::contains) || query.length() <= 20;
    }

    private boolean isStandaloneKnowledgeQuestion(String query) {
        return containsAny(query, "最新的项目", "最近的项目", "有哪些项目", "项目有哪些", "几个项目", "多少个项目", "项目数量",
                "几段工作经历", "多少段工作", "几家公司", "工作经历数量", "电话", "手机", "联系方式", "邮箱", "会哪些技术", "熟悉什么", "专业技能",
                "工作经历", "项目经历", "教育经历", "个人信息", "姓名");
    }

    private boolean isCompleteQuestion(String query) {
        return query.length() > 20
                && containsAny(query, "什么", "怎么", "如何", "为什么", "哪些", "是否", "能不能", "请")
                && CONTEXT_SIGNALS.stream().noneMatch(query::contains);
    }

    private boolean isSafeRewrite(String original, String rewritten, List<ChatMessage> recentMessages, String summary) {
        if (rewritten == null || rewritten.isBlank()) {
            return false;
        }
        String candidate = rewritten.trim();
        if (candidate.length() > properties.maxRewrittenLength()) {
            return false;
        }
        if (!preservesIntent(original, candidate)) {
            return false;
        }
        return !addsUnknownLatinEntity(original, candidate, recentMessages, summary);
    }

    private boolean preservesIntent(String original, String rewritten) {
        for (String word : INTENT_WORDS) {
            if (original.contains(word) && !rewritten.contains(word)) {
                return false;
            }
        }
        return true;
    }

    private boolean addsUnknownLatinEntity(String original, String rewritten, List<ChatMessage> recentMessages, String summary) {
        String evidence = (original + "\n" + conversationText(recentMessages) + "\n" + (summary == null ? "" : summary)).toLowerCase(Locale.ROOT);
        Matcher matcher = LATIN_TOKEN.matcher(rewritten);
        while (matcher.find()) {
            String token = matcher.group().toLowerCase(Locale.ROOT);
            if (!evidence.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private String latestTopic(List<ChatMessage> recentMessages) {
        if (recentMessages == null) {
            return "";
        }
        for (int i = recentMessages.size() - 1; i >= 0; i--) {
            ChatMessage message = recentMessages.get(i);
            if ("user".equals(message.role()) && message.content() != null && message.content().trim().length() > 8) {
                return message.content().trim();
            }
        }
        return "";
    }

    private List<ChatMessage> limitedHistory(List<ChatMessage> recentMessages) {
        if (recentMessages == null || recentMessages.isEmpty()) {
            return List.of();
        }
        int limit = Math.max(1, properties.maxHistoryMessages());
        int from = Math.max(0, recentMessages.size() - limit);
        return recentMessages.subList(from, recentMessages.size());
    }

    private String conversationText(List<ChatMessage> recentMessages) {
        if (recentMessages == null || recentMessages.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (ChatMessage message : recentMessages) {
            if (message.content() != null) {
                text.append(message.content()).append('\n');
            }
        }
        return text.toString();
    }

    private QueryRewriteResult result(String originalQuery, String rewrittenQuery, boolean changed, String strategy, double confidence, String reason, Instant start) {
        return new QueryRewriteResult(originalQuery, rewrittenQuery, changed, strategy, confidence, reason,
                Duration.between(start, Instant.now()).toMillis());
    }

    private String normalizeProvider(String provider) {
        return provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private boolean containsAny(String value, String... needles) {
        return Arrays.stream(needles).anyMatch(value::contains);
    }
}
