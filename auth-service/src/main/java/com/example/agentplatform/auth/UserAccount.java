package com.example.agentplatform.auth;

import java.time.Instant;

record UserAccount(
        String userId,
        String username,
        String passwordHash,
        String displayName,
        String role,
        String status,
        Instant createTime,
        Instant updateTime
) {
    boolean active() {
        return "ACTIVE".equals(status);
    }
}
