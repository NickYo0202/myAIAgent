package com.example.agentplatform.service.chat;

public record QueryRewriteModelResult(
        String originalQuery,
        String rewrittenQuery,
        boolean changed,
        double confidence,
        String reason
) {
}
