package com.example.agentplatform.common.auth;

import java.util.Optional;

public final class CurrentUserContext {
    private static final ThreadLocal<CurrentUser> CURRENT_USER = new ThreadLocal<>();

    private CurrentUserContext() {
    }

    public static void set(CurrentUser currentUser) {
        CURRENT_USER.set(currentUser);
    }

    public static Optional<CurrentUser> currentUser() {
        return Optional.ofNullable(CURRENT_USER.get());
    }

    public static CurrentUser requireCurrentUser() {
        return currentUser().orElseThrow(() -> new IllegalStateException("current user is not available"));
    }

    public static void clear() {
        CURRENT_USER.remove();
    }
}
