package com.example.agentplatform.auth;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

@Service
class AuthService {
    private static final int MAX_USERNAME_LENGTH = 64;
    private static final int MAX_DISPLAY_NAME_LENGTH = 128;
    private static final int MAX_PASSWORD_LENGTH = 128;

    private final UserAccountRepository userAccountRepository;
    private final UserSessionRepository userSessionRepository;
    private final PasswordEncoder passwordEncoder;
    private final AccessTokenService accessTokenService;
    private final AuthProperties authProperties;
    private final SecureRandom secureRandom = new SecureRandom();

    AuthService(
            UserAccountRepository userAccountRepository,
            UserSessionRepository userSessionRepository,
            PasswordEncoder passwordEncoder,
            AccessTokenService accessTokenService,
            AuthProperties authProperties
    ) {
        this.userAccountRepository = userAccountRepository;
        this.userSessionRepository = userSessionRepository;
        this.passwordEncoder = passwordEncoder;
        this.accessTokenService = accessTokenService;
        this.authProperties = authProperties;
    }

    @Transactional
    UserResponse register(RegisterRequest request) {
        requireRequest(request);
        String username = normalizeRequired(request.username(), "username", MAX_USERNAME_LENGTH);
        String displayName = normalizeRequired(request.displayName(), "displayName", MAX_DISPLAY_NAME_LENGTH);
        String password = normalizeRequired(request.password(), "password", MAX_PASSWORD_LENGTH);
        if (userAccountRepository.findByUsername(username).isPresent()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "username already exists");
        }
        Instant now = Instant.now();
        UserAccount userAccount = new UserAccount(
                UUID.randomUUID().toString(),
                username,
                passwordEncoder.encode(password),
                displayName,
                "USER",
                "ACTIVE",
                now,
                now
        );
        userAccountRepository.insert(userAccount);
        return UserResponse.from(userAccount);
    }

    @Transactional
    AuthTokens login(LoginRequest request) {
        requireRequest(request);
        String username = normalizeRequired(request.username(), "username", MAX_USERNAME_LENGTH);
        String password = normalizeRequired(request.password(), "password", MAX_PASSWORD_LENGTH);
        UserAccount userAccount = userAccountRepository.findByUsername(username)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid username or password"));
        if (!userAccount.active()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "user is disabled");
        }
        if (!passwordEncoder.matches(password, userAccount.passwordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid username or password");
        }
        return buildTokens(userAccount, newRefreshSession());
    }

    @Transactional
    void logout(String refreshToken) {
        String rawRefreshToken = normalizeRequired(refreshToken, "refreshToken");
        userSessionRepository.revokeByRefreshTokenHash(hashRefreshToken(rawRefreshToken), Instant.now());
    }

    @Transactional
    AuthTokens refresh(String refreshToken) {
        String rawRefreshToken = normalizeRequired(refreshToken, "refreshToken");
        Instant now = Instant.now();
        UserSession userSession = userSessionRepository.findActiveByRefreshTokenHash(hashRefreshToken(rawRefreshToken))
                .filter(session -> session.activeAt(now))
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "refresh token is invalid or expired"));
        UserAccount userAccount = userAccountRepository.findByUserId(userSession.userId())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "refresh token is invalid or expired"));
        if (!userAccount.active()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "user is disabled");
        }
        if (userSessionRepository.revokeById(userSession.id(), now) != 1) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "refresh token is invalid or expired");
        }
        return buildTokens(userAccount, newRefreshSession());
    }

    UserResponse currentUser(String authorizationHeader) {
        UserAccount userAccount = resolveUser(authorizationHeader);
        return UserResponse.from(userAccount);
    }

    @Transactional
    UserResponse updateDisplayName(String authorizationHeader, UpdateProfileRequest request) {
        requireRequest(request);
        UserAccount userAccount = resolveUser(authorizationHeader);
        String displayName = normalizeRequired(request.displayName(), "displayName", MAX_DISPLAY_NAME_LENGTH);
        Instant now = Instant.now();
        userAccountRepository.updateDisplayName(userAccount.userId(), displayName, now);
        return userAccountRepository.findByUserId(userAccount.userId())
                .map(UserResponse::from)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token"));
    }

    @Transactional
    void changePassword(String authorizationHeader, ChangePasswordRequest request) {
        requireRequest(request);
        UserAccount userAccount = resolveUser(authorizationHeader);
        String oldPassword = normalizeRequired(request.oldPassword(), "oldPassword", MAX_PASSWORD_LENGTH);
        String newPassword = normalizeRequired(request.newPassword(), "newPassword", MAX_PASSWORD_LENGTH);
        if (!passwordEncoder.matches(oldPassword, userAccount.passwordHash())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "old password is incorrect");
        }
        Instant now = Instant.now();
        userAccountRepository.updatePassword(userAccount.userId(), passwordEncoder.encode(newPassword), now);
        userSessionRepository.revokeAllByUserId(userAccount.userId(), now);
    }

    private AuthTokens buildTokens(UserAccount userAccount, NewRefreshSession refreshSession) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(authProperties.getAccessTokenTtl());
        String accessToken = accessTokenService.createAccessToken(userAccount, now);
        String refreshToken = refreshSession.rawRefreshToken();
        userSessionRepository.insert(
                UUID.randomUUID().toString(),
                userAccount.userId(),
                hashRefreshToken(refreshToken),
                now.plus(authProperties.getRefreshTokenTtl()),
                now
        );
        return new AuthTokens(
                accessToken,
                refreshToken,
                expiresAt,
                UserResponse.from(userAccount)
        );
    }

    private NewRefreshSession newRefreshSession() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String refreshToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        return new NewRefreshSession(refreshToken);
    }

    private UserAccount resolveUser(String authorizationHeader) {
        String token = extractBearerToken(authorizationHeader);
        String userId = accessTokenService.parseAccessToken(token).userId();
        UserAccount userAccount = userAccountRepository.findByUserId(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token"));
        if (!userAccount.active()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "user is disabled");
        }
        return userAccount;
    }

    private String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "missing bearer token");
        }
        if (!authorizationHeader.startsWith("Bearer ")) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "missing bearer token");
        }
        String token = authorizationHeader.substring("Bearer ".length()).trim();
        if (token.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "missing bearer token");
        }
        return token;
    }

    private String hashRefreshToken(String refreshToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(refreshToken.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("failed to hash refresh token", exception);
        }
    }

    private String normalizeRequired(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, fieldName + " is required");
        }
        return value.trim();
    }

    private String normalizeRequired(String value, String fieldName, int maxLength) {
        String normalized = normalizeRequired(value, fieldName);
        if (normalized.length() > maxLength) {
            throw new ApiException(HttpStatus.BAD_REQUEST, fieldName + " must be at most " + maxLength + " characters");
        }
        return normalized;
    }

    private void requireRequest(Object request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid request");
        }
    }

    private record NewRefreshSession(String rawRefreshToken) {
    }
}
