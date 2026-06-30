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

import org.springframework.web.bind.annotation.*;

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
    public ApiResponse<ChatSession> updateSummary(@RequestBody SummaryUpdateRequest request) {
        ChatSession session = sessions.get(request.sessionId());
        if (session == null) {
            return ApiResponse.failure("会话不存在");
        }
        ChatSession updated = new ChatSession(session.id(), session.title(), memoryService.updateSummary(session), session.createTime(), Instant.now(), session.messages());
        sessions.put(updated.id(), updated);
        memoryStore.saveSessions(sessions);
        return ApiResponse.success(updated);
    }

    @PostMapping("/long-term/save")
    public ApiResponse<LongTermMemoryView> save(@RequestBody LongTermMemorySaveRequest request) {
        return ApiResponse.success(longTermMemoryService.saveManual(request));
    }

    @PostMapping("/long-term/search")
    public ApiResponse<List<LongTermMemoryHit>> search(@RequestBody LongTermMemorySearchRequest request) {
        return ApiResponse.success(longTermMemoryService.search(request));
    }

    @GetMapping("/list")
    public ApiResponse<List<LongTermMemoryView>> list(@RequestParam(value = "userId", required = false) String userId) {
        return ApiResponse.success(longTermMemoryService.listActive(userId));
    }

    @PostMapping("/save")
    public ApiResponse<LongTermMemoryView> saveMemory(@RequestBody LongTermMemorySaveRequest request) {
        return ApiResponse.success(longTermMemoryService.saveManual(request));
    }

    @PostMapping("/search")
    public ApiResponse<List<LongTermMemoryHit>> searchMemory(@RequestBody LongTermMemorySearchRequest request) {
        return ApiResponse.success(longTermMemoryService.search(request));
    }

    @DeleteMapping("/{memoryId}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable("memoryId") long memoryId,
                                                   @RequestParam(value = "userId", required = false) String userId) {
        boolean deleted = longTermMemoryService.delete(memoryId, userId);
        return ApiResponse.success(Map.of("memoryId", memoryId, "deleted", deleted));
    }

    @PostMapping("/clear")
    public ApiResponse<MemoryClearResult> clear(@RequestParam(value = "userId", required = false) String userId) {
        return ApiResponse.success(new MemoryClearResult(longTermMemoryService.clear(userId)));
    }

    @GetMapping("/settings")
    public ApiResponse<MemorySetting> settings(@RequestParam(value = "userId", required = false) String userId) {
        return ApiResponse.success(longTermMemoryService.settings(userId));
    }

    @PostMapping("/settings")
    public ApiResponse<MemorySetting> updateSettings(@RequestBody MemorySettingRequest request) {
        return ApiResponse.success(longTermMemoryService.updateSettings(request));
    }

    @GetMapping("/metrics")
    public ApiResponse<MemoryMetrics> metrics(@RequestParam(value = "userId", required = false) String userId) {
        return ApiResponse.success(longTermMemoryService.metrics(userId));
    }

    @PostMapping("/lifecycle/run")
    public ApiResponse<Map<String, Integer>> runLifecycle(@RequestParam(value = "userId", required = false) String userId) {
        return ApiResponse.success(longTermMemoryService.runLifecycle(userId));
    }

    @GetMapping("/logs")
    public ApiResponse<List<MemoryLogEntry>> logs(@RequestParam("memoryId") long memoryId,
                                                  @RequestParam(value = "userId", required = false) String userId) {
        return ApiResponse.success(longTermMemoryService.logs(memoryId, userId));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ApiResponse<Void> badRequest(IllegalArgumentException exception) {
        return ApiResponse.failure(exception.getMessage());
    }
}
