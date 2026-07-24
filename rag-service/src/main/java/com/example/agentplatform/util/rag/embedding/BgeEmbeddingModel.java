package com.example.agentplatform.util.rag.embedding;

import com.example.agentplatform.domain.rag.Vector;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.time.Duration;

import java.util.*;

public class BgeEmbeddingModel implements EmbeddingModel {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String baseUrl = envOrDefault("BGE_BASE_URL", "");
    private final String apiKey = envOrDefault("BGE_API_KEY", "");
    private final String model = envOrDefault("BGE_MODEL", "BAAI/bge-m3");
    private final int dimensions = Integer.parseInt(envOrDefault("BGE_DIMENSIONS", "1024"));

    @Override
    public Vector embed(String text) {
        return embedBatch(List.of(text == null ? "" : text)).get(0);
    }

    @Override
    public List<Vector> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (texts.size() > 32) {
            throw new IllegalArgumentException("单次 BGE embedding 请求最多 32 条。");
        }
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("BGE_BASE_URL 未配置");
        }
        Map<String, Object> body = Map.of("model", model, "input", texts);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/embeddings"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (!apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE embedding 请求失败：HTTP " + response.statusCode());
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object data = payload.get("data");
            if (data instanceof List<?> list && list.size() == texts.size()) {
                List<Vector> vectors = new ArrayList<>(list.size());
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> row) || !(row.get("embedding") instanceof List<?> values)) {
                        throw new IllegalStateException("BGE embedding 响应格式不正确");
                    }
                    double[] vector = new double[values.size()];
                    for (int i = 0; i < values.size(); i++) {
                        vector[i] = ((Number) values.get(i)).doubleValue();
                    }
                    vectors.add(new Vector(vector));
                }
                return vectors;
            }
            throw new IllegalStateException("BGE embedding 响应格式不正确");
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }

    @Override
    public boolean supportsExactTokenCounts() {
        return true;
    }

    @Override
    public List<Integer> tokenCounts(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (texts.size() > 32) {
            throw new IllegalArgumentException("单次 BGE tokenize 请求最多 32 条。");
        }
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("BGE_BASE_URL 未配置");
        }
        Map<String, Object> body = Map.of(
                "inputs", texts,
                "add_special_tokens", true
        );
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(nativeBaseUrl(baseUrl) + "/tokenize"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (!apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> response = httpClient.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("BGE tokenize 请求失败：HTTP " + response.statusCode());
            }
            List<List<Map<String, Object>>> tokenized = objectMapper.readValue(
                    response.body(), new TypeReference<>() {});
            if (tokenized.size() != texts.size()) {
                throw new IllegalStateException("BGE tokenize 响应数量不一致。");
            }
            return tokenized.stream().map(List::size).toList();
        } catch (Exception exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    private String normalizeBaseUrl(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private String nativeBaseUrl(String value) {
        String normalized = normalizeBaseUrl(value);
        return normalized.endsWith("/v1")
                ? normalized.substring(0, normalized.length() - 3)
                : normalized;
    }

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}
