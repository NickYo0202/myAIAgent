package com.example.agentplatform.common.auth;

import java.util.Locale;

public record UserRole(String value) {
    public static final UserRole ADMIN = new UserRole("ADMIN");
    public static final UserRole USER = new UserRole("USER");

    public UserRole {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("role is required");
        }
        value = value.trim().toUpperCase(Locale.ROOT);
    }

    public static UserRole from(String value) {
        UserRole role = new UserRole(value);
        if (ADMIN.equals(role)) {
            return ADMIN;
        }
        if (USER.equals(role)) {
            return USER;
        }
        return role;
    }

    public boolean isAdmin() {
        return ADMIN.equals(this);
    }

    public boolean isUser() {
        return USER.equals(this);
    }

    @Override
    public String toString() {
        return value;
    }
}
