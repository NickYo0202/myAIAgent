package com.example.agentplatform.controller.chat;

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

@RestController
@RequestMapping("/api/query")

public class QueryRewriteController {
    private final ChatMemoryStore memoryStore;
    private final QueryRewriteService rewriteService = new QueryRewriteService();

    public QueryRewriteController(ChatMemoryStore memoryStore) {
        this.memoryStore = memoryStore;
    }

    @PostMapping("/rewrite")
    public ApiResponse<QueryRewriteResponse> rewrite(@RequestBody QueryRewriteRequest request) {
        ChatSession session = memoryStore.loadSessions().get(request.sessionId());
        List<ChatMessage> messages = session == null ? List.of() : session.messages();
        String summary = session == null ? "" : session.summary();
        String rewritten = rewriteService.rewrite(request.userQuery(), tail(messages, 10), summary);
        return ApiResponse.success(new QueryRewriteResponse(rewritten));
    }

    private List<ChatMessage> tail(List<ChatMessage> messages, int limit) {
        int from = Math.max(0, messages.size() - limit);
        return messages.subList(from, messages.size());
    }
}
