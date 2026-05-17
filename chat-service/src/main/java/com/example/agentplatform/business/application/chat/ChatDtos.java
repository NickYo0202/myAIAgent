package com.example.agentplatform.business.application.chat;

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

record CreateSessionRequest(String title) {
}

record SendMessageRequest(String sessionId, String content, String model) {
}

record ChatSession(String id, String title, String summary, Instant createTime, Instant updateTime, List<ChatMessage> messages) {
}

record ChatMessage(String id, String role, String content, int tokenCount, boolean summarized, Map<String, Object> metadata, Instant createTime) {
}

record QueryRewriteRequest(String sessionId, String userQuery) {
}

record QueryRewriteResponse(String rewrittenQuery) {
}

record SummaryUpdateRequest(String sessionId) {
}

record LongTermMemorySaveRequest(String sessionId, String content, String memoryType, double importanceScore) {
}

record LongTermMemorySearchRequest(String query, int topK) {
}

record UserMemory(String id, String userId, String memoryType, String content, double importanceScore, String sourceSessionId, Instant createTime) {
}

