package com.example.agentplatform.util.chat.client;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import com.example.agentplatform.common.web.ApiResponse;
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

public class ModelRouter {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String deepSeekApiKey = System.getenv().getOrDefault("DEEPSEEK_API_KEY", "").trim();
    private final String deepSeekBaseUrl = System.getenv().getOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com").trim();
    private final String deepSeekModel = System.getenv().getOrDefault("DEEPSEEK_MODEL", "deepseek-chat").trim();
    private final String qwenApiKey = System.getenv().getOrDefault("QWEN_API_KEY", "").trim();
    private final String qwenBaseUrl = System.getenv().getOrDefault("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1").trim();
    private final String qwenModel = System.getenv().getOrDefault("QWEN_MODEL", "qwen3.6-plus").trim();

    public String chat(String model, String prompt) {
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
