package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.LongTermMemoryRepository;
import com.example.agentplatform.domain.chat.MemoryLogEntry;
import com.example.agentplatform.domain.chat.MemoryMetrics;

import java.util.List;
import java.util.Map;

public class MemoryMetricsService {
    private final LongTermMemoryRepository repository;
    private final String userId;

    public MemoryMetricsService(LongTermMemoryRepository repository, String userId) {
        this.repository = repository;
        this.userId = userId;
    }

    public MemoryMetrics metrics() {
        Map<String, Long> statuses = repository.countByStatus(userId);
        Map<String, Long> actions = repository.countLogActions(userId);
        long total = statuses.values().stream().mapToLong(Long::longValue).sum();
        long active = statuses.getOrDefault("ACTIVE", 0L);
        long recallHits = actions.getOrDefault("RECALL_HIT", 0L);
        long conflicts = actions.getOrDefault("CONFLICT_RESOLVED", 0L);
        long expired = statuses.getOrDefault("EXPIRED", 0L);
        long deleted = statuses.getOrDefault("DELETED", 0L);
        long actionTotal = actions.values().stream().mapToLong(Long::longValue).sum();
        double utilizationRate = active == 0 ? 0.0 : (double) recallHits / active;
        double conflictRate = actionTotal == 0 ? 0.0 : (double) conflicts / actionTotal;
        return new MemoryMetrics(total, statuses, actions, recallHits, utilizationRate, conflicts, conflictRate, expired, deleted);
    }

    public List<MemoryLogEntry> logs(long memoryId) {
        return repository.logsByMemoryId(userId, memoryId);
    }
}
