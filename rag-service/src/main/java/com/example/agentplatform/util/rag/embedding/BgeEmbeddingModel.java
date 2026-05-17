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
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("BGE_BASE_URL 未配置");
        }
        Map<String, Object> body = Map.of("model", model, "input", text == null ? "" : text);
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
            if (data instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
                Object embedding = first.get("embedding");
                if (embedding instanceof List<?> values) {
                    double[] vector = new double[values.size()];
                    for (int i = 0; i < values.size(); i++) {
                        vector[i] = ((Number) values.get(i)).doubleValue();
                    }
                    return new Vector(vector);
                }
            }
            throw new IllegalStateException("BGE embedding 响应格式不正确");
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

    private String envOrDefault(String name, String fallback) {
        String value = Optional.ofNullable(System.getenv(name)).orElse("").trim();
        return value.isBlank() ? fallback : value;
    }
}
