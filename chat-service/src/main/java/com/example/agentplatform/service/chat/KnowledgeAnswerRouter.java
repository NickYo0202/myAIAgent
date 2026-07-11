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

import org.springframework.http.MediaType;

import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import java.util.*;

/**
 * 聊天回答的路由层：先请求 RAG 知识库，只有知识库没有有效答案时才退到长期记忆提示词。
 * 这里不直接让通用模型回答未知问题，目的是把“有依据回答”和“拒答”边界固定下来。
 */

public class KnowledgeAnswerRouter {
    private static final String UNKNOWN_ANSWER = "不知道。当前知识库中没有找到可回答这个问题的依据。";

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String ragBaseUrl = System.getenv().getOrDefault("RAG_BASE_URL", "http://rag-service:8083/api/rag").trim();

    public String answer(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String memoryContext) {
        return answerDetailed(originalQuestion, rewrittenQuery, summary, recentMessages, memoryContext).answer();
    }

    public KnowledgeAnswerResult answerDetailed(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String memoryContext) {
        return answerDetailed(originalQuestion, rewrittenQuery, summary, recentMessages, memoryContext, null);
    }

    public KnowledgeAnswerResult answerDetailed(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String memoryContext, String authorizationHeader) {
        if (originalQuestion == null || originalQuestion.isBlank()) {
            return new KnowledgeAnswerResult(UNKNOWN_ANSWER, false);
        }
        Optional<String> knowledgeAnswer = queryKnowledgeBase(originalQuestion, rewrittenQuery, summary, recentMessages, authorizationHeader);
        if (knowledgeAnswer.isPresent()) {
            return new KnowledgeAnswerResult(knowledgeAnswer.get(), true);
        }
        if (memoryContext != null && !memoryContext.isBlank()) {
            return new KnowledgeAnswerResult(new ModelRouter().chat("deepseek", buildMemoryPrompt(originalQuestion, rewrittenQuery, summary, recentMessages, memoryContext)), false);
        }
        return new KnowledgeAnswerResult(UNKNOWN_ANSWER, false);
    }

    private String buildMemoryPrompt(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String memoryContext) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业级 AI Agent 平台中的中文助手。\n");
        prompt.append("请优先根据长期记忆回答用户偏好、项目背景、长期约束类问题；不要把长期记忆伪装成知识库事实。\n");
        if (summary != null && !summary.isBlank()) {
            prompt.append("\n【会话摘要】\n").append(summary).append('\n');
        }
        prompt.append("\n").append(memoryContext).append('\n');
        if (recentMessages != null && !recentMessages.isEmpty()) {
            prompt.append("\n【最近消息】\n");
            recentMessages.stream().limit(8).forEach(message -> prompt.append(message.role()).append(": ").append(message.content()).append('\n'));
        }
        prompt.append("\n【当前问题】\n").append(rewrittenQuery == null || rewrittenQuery.isBlank() ? originalQuestion : rewrittenQuery);
        return prompt.toString();
    }

    private Optional<String> queryKnowledgeBase(String originalQuestion, String rewrittenQuery, String summary, List<ChatMessage> recentMessages, String authorizationHeader) {
        Map<String, Object> body = Map.of("question", rewrittenQuery == null || rewrittenQuery.isBlank() ? originalQuestion : rewrittenQuery, "topK", 5);
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(ragBaseUrl) + "/query"))
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (authorizationHeader != null && !authorizationHeader.isBlank()) {
                requestBuilder.header("Authorization", authorizationHeader);
            }
            HttpRequest request = requestBuilder.build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            if (!(payload.get("code") instanceof Number code) || code.intValue() != 0) {
                return Optional.empty();
            }
            Object data = payload.get("data");
            if (!(data instanceof Map<?, ?> dataMap)) {
                return Optional.empty();
            }
            Object sources = dataMap.get("sources");
            if (!(sources instanceof List<?> sourceList) || sourceList.isEmpty()) {
                return Optional.empty();
            }
            Object answer = dataMap.get("answer");
            if (answer instanceof String text && !text.isBlank() && isUsefulKnowledgeAnswer(text)) {
                return Optional.of(text.trim());
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private boolean isUsefulKnowledgeAnswer(String answer) {
        String text = answer.trim();
        List<String> refusalSignals = List.of(
                "无法回答",
                "无法找到",
                "没有找到",
                "未找到",
                "未包含",
                "没有任何内容",
                "资料不足",
                "无法给出",
                "不能回答"
        );
        return refusalSignals.stream().noneMatch(text::contains);
    }

    private String normalizeBaseUrl(String baseUrl) {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
