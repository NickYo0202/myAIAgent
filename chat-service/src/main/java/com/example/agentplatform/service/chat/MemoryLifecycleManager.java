package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.LongTermMemoryRepository;
import com.example.agentplatform.domain.chat.LongTermMemoryRecord;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

public class MemoryLifecycleManager {
    private static final int STALE_DAYS = 90;
    private static final double STALE_MAX_IMPORTANCE = 0.35;

    private final LongTermMemoryRepository repository;
    private final String userId;

    public MemoryLifecycleManager(LongTermMemoryRepository repository, String userId) {
        this.repository = repository;
        this.userId = userId;
    }

    public Map<String, Integer> run() {
        Instant now = Instant.now();
        Instant staleCutoff = now.minus(STALE_DAYS, ChronoUnit.DAYS);
        var expiring = repository.listExpirable(userId, now);
        var stale = repository.listStaleActive(userId, staleCutoff, STALE_MAX_IMPORTANCE);
        int expired = repository.expireDue(userId);
        int decayed = repository.decayStale(userId, staleCutoff, STALE_MAX_IMPORTANCE);
        for (LongTermMemoryRecord memory : expiring) {
            repository.log(memory.id(), "EXPIRE", "system", memory.content(), "{}");
        }
        for (LongTermMemoryRecord memory : stale) {
            if (expiring.stream().noneMatch(expiredMemory -> expiredMemory.id() == memory.id())) {
                repository.log(memory.id(), "DECAY", "system", memory.content(), "{}");
            }
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        result.put("expired", expired);
        result.put("decayed", decayed);
        return result;
    }
}
