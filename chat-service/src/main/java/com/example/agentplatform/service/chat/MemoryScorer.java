package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.LongTermMemoryRecord;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

public class MemoryScorer {
    public double finalScore(double vectorScore, LongTermMemoryRecord memory) {
        double accessBoost = Math.min(0.05, memory.accessCount() * 0.005);
        double lifecycleFactor = "DECAY".equals(memory.status()) ? 0.82 : 1.0;
        return (vectorScore * 0.72 + memory.importanceScore() * 0.23 + accessBoost) * lifecycleFactor;
    }

    public Set<String> tokens(String content) {
        if (content == null || content.isBlank()) {
            return Set.of();
        }
        return java.util.Arrays.stream(content.toLowerCase(Locale.ROOT).split("[\\s,，。；;、：:！!？?]+"))
                .map(String::trim)
                .filter(token -> !token.isBlank())
                .collect(Collectors.toSet());
    }
}
