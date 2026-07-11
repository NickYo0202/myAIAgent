package com.example.agentplatform.auth;

import java.time.Instant;

record UserSession(
        long id,
        String sessionId,
        String userId,
        String refreshTokenHash,
        String status,
        Instant expiresAt,
        Instant createTime,
        Instant updateTime,
        Instant revokedAt
) {
    boolean activeAt(Instant now) {
        return "ACTIVE".equals(status) && expiresAt.isAfter(now);
    }
}
