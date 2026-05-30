package com.example.agentplatform.util.rag.rerank;

import com.example.agentplatform.domain.rag.RerankResult;
import com.example.agentplatform.service.rag.RagReranker;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class BgeRerankerClient implements RagReranker {
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String baseUrl;
    private final String model;
    private final Duration timeout;

    public BgeRerankerClient(String baseUrl, String model, int timeoutSeconds) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.model = model == null ? "" : model.trim();
        this.timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        this.httpClient = HttpClient.newBuilder().connectTimeout(this.timeout).build();
    }

    @Override
    public List<RerankResult> rerank(String query, List<String> documents) {
        if (baseUrl.isBlank() || query == null || query.isBlank() || documents == null || documents.isEmpty()) {
            return List.of();
        }
        try {
            HttpResponse<String> response = post(query, documents, "texts");
            if (response.statusCode() == 400 || response.statusCode() == 422) {
                response = post(query, documents, "documents");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE rerank 请求失败：HTTP " + response.statusCode());
            }
            Object payload = objectMapper.readValue(response.body(), Object.class);
            return parseResults(payload, documents.size());
        } catch (Exception exception) {
            throw new IllegalStateException("BGE rerank 请求失败：" + exception.getMessage(), exception);
        }
    }

    private HttpResponse<String> post(String query, List<String> documents, String documentsField) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!model.isBlank()) {
            body.put("model", model);
        }
        body.put("query", query);
        body.put(documentsField, documents);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/rerank"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private List<RerankResult> parseResults(Object payload, int documentCount) {
        Object rows = payload;
        if (payload instanceof Map<?, ?> map) {
            rows = firstPresent(map, "data", "results", "rerank_results");
        }
        if (!(rows instanceof List<?> list)) {
            return List.of();
        }
        List<RerankResult> results = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> row) {
                int index = intValue(firstPresent(row, "index", "document_index"));
                double score = doubleValue(firstPresent(row, "score", "relevance_score"));
                if (index >= 0 && index < documentCount && !Double.isNaN(score) && !Double.isInfinite(score)) {
                    results.add(new RerankResult(index, score));
                }
            }
        }
        return results.stream()
                .sorted(Comparator.comparingDouble(RerankResult::score).reversed())
                .toList();
    }

    private Object firstPresent(Map<?, ?> row, String... keys) {
        for (String key : keys) {
            if (row.containsKey(key)) {
                return row.get(key);
            }
        }
        return null;
    }

    private int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return -1;
        }
    }

    private double doubleValue(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Exception ignored) {
            return Double.NaN;
        }
    }

    private String normalizeBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }
}
