package com.example.agentplatform.controller.chat;

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.domain.chat.LongTermMemoryView;
import com.example.agentplatform.domain.chat.MemoryLogEntry;
import com.example.agentplatform.domain.chat.MemoryMetrics;
import com.example.agentplatform.service.chat.LongTermMemoryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/admin/memory")
public class AdminMemoryController {
    private final LongTermMemoryService longTermMemoryService;

    public AdminMemoryController(LongTermMemoryService longTermMemoryService) {
        this.longTermMemoryService = longTermMemoryService;
    }

    @GetMapping("/users/{userId}")
    public ApiResponse<List<LongTermMemoryView>> userMemories(@PathVariable("userId") String userId) {
        return ApiResponse.success(longTermMemoryService.listActive(userId));
    }

    @GetMapping("/users/{userId}/metrics")
    public ApiResponse<MemoryMetrics> userMetrics(@PathVariable("userId") String userId) {
        return ApiResponse.success(longTermMemoryService.metrics(userId));
    }

    @GetMapping("/users/{userId}/logs")
    public ApiResponse<List<MemoryLogEntry>> userLogs(@PathVariable("userId") String userId,
                                                      @RequestParam("memoryId") long memoryId) {
        return ApiResponse.success(longTermMemoryService.logs(memoryId, userId));
    }
}
