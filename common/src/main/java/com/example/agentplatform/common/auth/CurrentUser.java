package com.example.agentplatform.common.auth;

import java.util.Objects;

public record CurrentUser(String userId, String username, UserRole role) {
    public CurrentUser {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId is required");
        }
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username is required");
        }
        role = Objects.requireNonNull(role, "role is required");
    }

    public boolean isAdmin() {
        return role.isAdmin();
    }
}
