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
import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.config.chat.CurrentUserExchange;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

import java.util.*;

@RestController
@RequestMapping("/api/query")

public class QueryRewriteController {
    private final ChatPersistenceRepository persistenceRepository;
    private final RecentMessageCache recentMessageCache;
    private final QueryRewriteService rewriteService;
    private final QueryRewriteMetrics rewriteMetrics;

    public QueryRewriteController(ChatPersistenceRepository persistenceRepository, RecentMessageCache recentMessageCache,
                                  QueryRewriteService rewriteService, QueryRewriteMetrics rewriteMetrics) {
        this.persistenceRepository = persistenceRepository;
        this.recentMessageCache = recentMessageCache;
        this.rewriteService = rewriteService;
        this.rewriteMetrics = rewriteMetrics;
    }

    @PostMapping("/rewrite")
    public ApiResponse<QueryRewriteResponse> rewrite(@RequestBody QueryRewriteRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = CurrentUserExchange.required(exchange);
        ChatSessionState session = persistenceRepository.findSession(request.sessionId()).orElse(null);
        if (session != null && (session.userId() == null || session.userId().isBlank() || !session.userId().equals(currentUser.userId()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
        List<ChatMessage> messages = session == null ? List.of() : recentMessageCache.getOrLoad(
                session.id(), session.lastMessageSequence(), () -> persistenceRepository.recentMessages(session.id(), 20));
        String summary = session == null ? "" : session.summary();
        QueryRewriteResult result = rewriteService.rewriteDetailed(request.userQuery(), tail(messages, 10), summary);
        return ApiResponse.success(new QueryRewriteResponse(result.rewrittenQuery(), result.changed(), result.strategy(), result.confidence(), result.reason(), result.latencyMs()));
    }

    @GetMapping("/rewrite/metrics")
    public ApiResponse<Map<String, Object>> metrics() {
        return ApiResponse.success(rewriteMetrics.snapshot());
    }

    private List<ChatMessage> tail(List<ChatMessage> messages, int limit) {
        int from = Math.max(0, messages.size() - limit);
        return messages.subList(from, messages.size());
    }
}
