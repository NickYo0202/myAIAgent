package com.example.agentplatform.service.chat;

public record QueryRewriteResult(
        String originalQuery,
        String rewrittenQuery,
        boolean changed,
        String strategy,
        double confidence,
        String reason,
        long latencyMs
) {
}
