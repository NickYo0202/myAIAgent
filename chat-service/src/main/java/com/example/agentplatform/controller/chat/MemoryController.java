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

import java.time.Instant;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/memory")

public class MemoryController {
    private final ChatMemoryStore memoryStore;
    private final Map<String, ChatSession> sessions;
    private final MemoryService memoryService;
    private final LongTermMemoryService longTermMemoryService;

    public MemoryController(LongTermMemoryService longTermMemoryService, ChatMemoryStore memoryStore) {
        this.longTermMemoryService = longTermMemoryService;
        this.memoryStore = memoryStore;
        this.sessions = new ConcurrentHashMap<>(memoryStore.loadSessions());
        this.memoryService = new MemoryService(memoryStore, sessions);
    }

    @PostMapping("/summary/update")
    public ApiResponse<ChatSession> updateSummary(@RequestBody SummaryUpdateRequest request, ServerWebExchange exchange) {
        CurrentUser currentUser = currentUser(exchange);
        ChatSession session = sessions.get(request.sessionId());
        if (session == null) {
            return ApiResponse.failure("会话不存在");
        }
        assertSessionOwner(session, currentUser);
        ChatSession updated = new ChatSession(session.id(), session.title(), memoryService.updateSummary(session), session.createTime(), Instant.now(), session.messages(), session.userId());
        sessions.put(updated.id(), updated);
        memoryStore.saveSessions(sessions);
        return ApiResponse.success(updated);
    }

    @PostMapping("/long-term/save")
    public ApiResponse<LongTermMemoryView> save(@RequestBody LongTermMemorySaveRequest request, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.saveManual(withUser(request, currentUser(exchange).userId())));
    }

    @PostMapping("/long-term/search")
    public ApiResponse<List<LongTermMemoryHit>> search(@RequestBody LongTermMemorySearchRequest request, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.search(withUser(request, currentUser(exchange).userId())));
    }

    @GetMapping("/list")
    public ApiResponse<List<LongTermMemoryView>> list(@RequestParam(value = "userId", required = false) String ignoredUserId, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.listActive(currentUser(exchange).userId()));
    }

    @PostMapping("/save")
    public ApiResponse<LongTermMemoryView> saveMemory(@RequestBody LongTermMemorySaveRequest request, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.saveManual(withUser(request, currentUser(exchange).userId())));
    }

    @PostMapping("/search")
    public ApiResponse<List<LongTermMemoryHit>> searchMemory(@RequestBody LongTermMemorySearchRequest request, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.search(withUser(request, currentUser(exchange).userId())));
    }

    @DeleteMapping("/{memoryId}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable("memoryId") long memoryId,
                                                   @RequestParam(value = "userId", required = false) String ignoredUserId,
                                                   ServerWebExchange exchange) {
        boolean deleted = longTermMemoryService.delete(memoryId, currentUser(exchange).userId());
        return ApiResponse.success(Map.of("memoryId", memoryId, "deleted", deleted));
    }

    @PostMapping("/clear")
    public ApiResponse<MemoryClearResult> clear(@RequestParam(value = "userId", required = false) String ignoredUserId, ServerWebExchange exchange) {
        return ApiResponse.success(new MemoryClearResult(longTermMemoryService.clear(currentUser(exchange).userId())));
    }

    @GetMapping("/settings")
    public ApiResponse<MemorySetting> settings(@RequestParam(value = "userId", required = false) String ignoredUserId, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.settings(currentUser(exchange).userId()));
    }

    @PostMapping("/settings")
    public ApiResponse<MemorySetting> updateSettings(@RequestBody MemorySettingRequest request, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.updateSettings(withUser(request, currentUser(exchange).userId())));
    }

    @GetMapping("/metrics")
    public ApiResponse<MemoryMetrics> metrics(@RequestParam(value = "userId", required = false) String ignoredUserId, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.metrics(currentUser(exchange).userId()));
    }

    @PostMapping("/lifecycle/run")
    public ApiResponse<Map<String, Integer>> runLifecycle(@RequestParam(value = "userId", required = false) String ignoredUserId, ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.runLifecycle(currentUser(exchange).userId()));
    }

    @GetMapping("/logs")
    public ApiResponse<List<MemoryLogEntry>> logs(@RequestParam("memoryId") long memoryId,
                                                  @RequestParam(value = "userId", required = false) String ignoredUserId,
                                                  ServerWebExchange exchange) {
        return ApiResponse.success(longTermMemoryService.logs(memoryId, currentUser(exchange).userId()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ApiResponse<Void> badRequest(IllegalArgumentException exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    private CurrentUser currentUser(ServerWebExchange exchange) {
        return CurrentUserExchange.required(exchange);
    }

    private LongTermMemorySaveRequest withUser(LongTermMemorySaveRequest request, String userId) {
        if (request == null) {
            return new LongTermMemorySaveRequest(null, null, null, 0.0, userId);
        }
        return new LongTermMemorySaveRequest(request.sessionId(), request.content(), request.memoryType(), request.importanceScore(), userId);
    }

    private LongTermMemorySearchRequest withUser(LongTermMemorySearchRequest request, String userId) {
        if (request == null) {
            return new LongTermMemorySearchRequest(null, 0, userId);
        }
        return new LongTermMemorySearchRequest(request.query(), request.topK(), userId);
    }

    private MemorySettingRequest withUser(MemorySettingRequest request, String userId) {
        if (request == null) {
            return new MemorySettingRequest(null, null, userId);
        }
        return new MemorySettingRequest(request.enableMemoryWrite(), request.enableMemoryRecall(), userId);
    }

    private void assertSessionOwner(ChatSession session, CurrentUser currentUser) {
        if (session.userId() == null || session.userId().isBlank() || !session.userId().equals(currentUser.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }
}
