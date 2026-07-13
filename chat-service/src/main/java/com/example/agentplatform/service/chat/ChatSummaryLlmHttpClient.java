package com.example.agentplatform.service.chat;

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
public class ChatSummaryLlmHttpClient implements ChatSummaryLlmClient {
    private final QueryRewriteProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public ChatSummaryLlmHttpClient(QueryRewriteProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, properties.timeoutSeconds())))
                .build();
    }

    @Override
    public Optional<String> summarize(String provider, String prompt) {
        QueryRewriteProperties.Provider config = provider(provider);
        if (config == null || blank(config.apiKey()) || blank(config.baseUrl()) || blank(config.model())) {
            return Optional.empty();
        }
        try {
            Map<String, Object> body = Map.of(
                    "model", config.model(),
                    "stream", false,
                    "messages", List.of(
                            Map.of("role", "system", "content", "你是企业级对话滚动摘要器，只输出摘要正文。"),
                            Map.of("role", "user", "content", prompt)
                    )
            );
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalize(config.baseUrl()) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(Math.max(1, properties.timeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() { });
            Object choices = payload.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> choice
                    && choice.get("message") instanceof Map<?, ?> message
                    && message.get("content") instanceof String content && !content.isBlank()) {
                return Optional.of(content.trim());
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private QueryRewriteProperties.Provider provider(String name) {
        return switch (name == null ? "" : name.trim().toLowerCase()) {
            case "deepseek" -> properties.deepseek();
            case "qwen" -> properties.qwen();
            default -> null;
        };
    }

    private String normalize(String value) {
        String baseUrl = value == null ? "" : value.trim();
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
