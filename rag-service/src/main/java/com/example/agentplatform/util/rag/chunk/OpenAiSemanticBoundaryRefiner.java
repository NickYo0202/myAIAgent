package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.ParsedDocument;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class OpenAiSemanticBoundaryRefiner implements SemanticBoundaryRefiner {
    private static final int MAX_CALLS_PER_DOCUMENT = 10;
    private static final int MAX_UNITS_PER_CALL = 100;

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final HttpClient client;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OpenAiSemanticBoundaryRefiner(boolean enabled,
                                         String baseUrl,
                                         String apiKey,
                                         String model) {
        this.enabled = enabled;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null || model.isBlank() ? "deepseek-chat" : model.trim();
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public Set<String> boundaryAfter(ParsedDocument document, List<SemanticBoundaryUnit> units) {
        if (!enabled() || units == null || units.isEmpty()) {
            return Set.of();
        }
        Set<String> allowed = units.stream()
                .map(SemanticBoundaryUnit::id)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> result = new LinkedHashSet<>();
        int calls = 0;
        for (int start = 0; start < units.size() && calls < MAX_CALLS_PER_DOCUMENT;
             start += MAX_UNITS_PER_CALL, calls++) {
            int end = Math.min(units.size(), start + MAX_UNITS_PER_CALL);
            result.addAll(requestBoundaries(document, units.subList(start, end)));
        }
        result.retainAll(allowed);
        return Set.copyOf(result);
    }

    @Override
    public boolean enabled() {
        return enabled && !baseUrl.isBlank();
    }

    private Set<String> requestBoundaries(ParsedDocument document, List<SemanticBoundaryUnit> units) {
        try {
            List<Map<String, String>> candidates = units.stream()
                    .map(unit -> Map.of(
                            "id", unit.id(),
                            "blockId", unit.blockId(),
                            "type", unit.type().name(),
                            "text", unit.content()))
                    .toList();
            String instruction = """
                    你是文档结构边界分类器。只能从候选单元中选择适合在其后切分的 id。
                    不得改写、摘要或返回原文。只返回严格 JSON：{"boundaryAfter":["id"]}。
                    文档名：%s
                    候选：%s
                    """.formatted(document.name(), objectMapper.writeValueAsString(candidates));
            Map<String, Object> body = Map.of(
                    "model", model,
                    "temperature", 0,
                    "messages", List.of(Map.of("role", "user", "content", instruction)));
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (!apiKey.isBlank()) {
                request.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("语义边界模型请求失败：HTTP " + response.statusCode());
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {
            });
            String content = completionContent(payload);
            Map<String, Object> parsed = objectMapper.readValue(stripFence(content), new TypeReference<>() {
            });
            Object boundaries = parsed.get("boundaryAfter");
            if (!(boundaries instanceof List<?> values)) {
                return Set.of();
            }
            Set<String> allowed = units.stream()
                    .map(SemanticBoundaryUnit::id)
                    .collect(java.util.stream.Collectors.toSet());
            Set<String> result = new LinkedHashSet<>();
            values.stream().map(String::valueOf).filter(allowed::contains).forEach(result::add);
            return result;
        } catch (Exception exception) {
            throw new IllegalStateException("语义边界增强失败：" + exception.getMessage(), exception);
        }
    }

    private String completionContent(Map<String, Object> payload) {
        Object choices = payload.get("choices");
        if (!(choices instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?> choice)
                || !(choice.get("message") instanceof Map<?, ?> message)) {
            throw new IllegalStateException("语义边界模型响应格式不正确。");
        }
        Object content = message.get("content");
        if (content == null || String.valueOf(content).isBlank()) {
            throw new IllegalStateException("语义边界模型没有返回边界。");
        }
        return String.valueOf(content);
    }

    private String stripFence(String value) {
        String content = value == null ? "" : value.trim();
        if (!content.startsWith("```")) {
            return content;
        }
        int firstLine = content.indexOf('\n');
        int lastFence = content.lastIndexOf("```");
        if (firstLine >= 0 && lastFence > firstLine) {
            return content.substring(firstLine + 1, lastFence).trim();
        }
        return content;
    }

    private String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
