package com.example.agentplatform.auth;

import java.time.Instant;

record RegisterRequest(String username, String password, String displayName) {
}

record LoginRequest(String username, String password) {
}

record RefreshTokenRequest(String refreshToken) {
}

record UpdateProfileRequest(String displayName) {
}

record ChangePasswordRequest(String oldPassword, String newPassword) {
}

record AuthTokens(String accessToken, String refreshToken, Instant expiresAt, UserResponse user) {
}

record UserResponse(
        String userId,
        String username,
        String displayName,
        String role,
        String status,
        Instant createTime
) {
    static UserResponse from(UserAccount userAccount) {
        return new UserResponse(
                userAccount.userId(),
                userAccount.username(),
                userAccount.displayName(),
                userAccount.role(),
                userAccount.status(),
                userAccount.createTime()
        );
    }
}
