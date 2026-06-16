package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.ChatMessage;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class QueryRewriteLlmHttpClient implements QueryRewriteLlmClient {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final QueryRewriteProperties properties;
    private final HttpClient httpClient;

    public QueryRewriteLlmHttpClient(QueryRewriteProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, properties.timeoutSeconds())))
                .build();
    }

    @Override
    public Optional<QueryRewriteModelResult> rewrite(String provider, String userQuery, List<ChatMessage> recentMessages, String summary) {
        ProviderConfig config = provider(provider);
        if (config == null || isBlank(config.apiKey()) || isBlank(config.baseUrl()) || isBlank(config.model())) {
            return Optional.empty();
        }
        String prompt = buildPrompt(userQuery, recentMessages, summary);
        Map<String, Object> body = Map.of(
                "model", config.model(),
                "stream", false,
                "messages", List.of(
                        Map.of("role", "system", "content", "你是谨慎的中文查询改写器，只输出可解析 JSON。"),
                        Map.of("role", "user", "content", prompt)
                )
        );
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(config.baseUrl()) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(Math.max(1, properties.timeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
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
            return parseModelContent(content);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    Optional<QueryRewriteModelResult> parseModelContent(String text) {
        try {
            Map<String, Object> row = objectMapper.readValue(extractJson(text), new TypeReference<>() {});
            String originalQuery = string(row.get("originalQuery"));
            String rewrittenQuery = string(row.get("rewrittenQuery"));
            boolean changed = Boolean.TRUE.equals(row.get("changed"));
            double confidence = number(row.get("confidence"), 0.0);
            String reason = string(row.get("reason"));
            if (rewrittenQuery.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new QueryRewriteModelResult(originalQuery, rewrittenQuery, changed, confidence, reason));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private String buildPrompt(String userQuery, List<ChatMessage> recentMessages, String summary) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("根据最近对话，把当前用户问题改写成一个可独立检索的问题。\n");
        prompt.append("规则：\n");
        prompt.append("1. 不要添加最近对话和摘要中不存在的实体、人名、公司、技术栈或业务范围。\n");
        prompt.append("2. 不要把问题扩写成新的业务需求，只补全指代、省略和短追问所需上下文。\n");
        prompt.append("3. 保留用户核心意图；无法安全改写时 changed=false 且 rewrittenQuery 使用原问题。\n");
        prompt.append("4. 只输出 JSON：{\"originalQuery\":\"\",\"rewrittenQuery\":\"\",\"changed\":true,\"confidence\":0.8,\"reason\":\"\"}\n");
        if (!isBlank(summary)) {
            prompt.append("\n会话摘要：\n").append(summary.trim()).append('\n');
        }
        prompt.append("\n最近消息：\n");
        if (recentMessages != null) {
            recentMessages.forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        }
        prompt.append("\n当前问题：\n").append(userQuery == null ? "" : userQuery.trim());
        return prompt.toString();
    }

    private ProviderConfig provider(String name) {
        String normalized = name == null ? "" : name.trim().toLowerCase();
        return switch (normalized) {
            case "deepseek" -> providerConfig(properties.deepseek());
            case "qwen" -> providerConfig(properties.qwen());
            default -> null;
        };
    }

    private ProviderConfig providerConfig(QueryRewriteProperties.Provider provider) {
        return new ProviderConfig(provider.baseUrl(), provider.model(), provider.apiKey());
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

    private String normalizeBaseUrl(String value) {
        String baseUrl = value == null ? "" : value.trim();
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private String string(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private double number(Object value, double fallback) {
        if (value instanceof Number number) {
            return clamp(number.doubleValue());
        }
        try {
            return clamp(Double.parseDouble(String.valueOf(value)));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private record ProviderConfig(String baseUrl, String model, String apiKey) {
    }
}
