package com.example.agentplatform.common.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

public class JwtTokenParser {
    private static final int UNAUTHORIZED = 401;

    private final ObjectMapper objectMapper;
    private final JwtAuthProperties properties;

    public JwtTokenParser(ObjectMapper objectMapper, JwtAuthProperties properties) {
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.properties.validate();
    }

    public CurrentUser parseBearerToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw unauthorized("missing bearer token");
        }
        if (!authorizationHeader.startsWith("Bearer ")) {
            throw unauthorized("missing bearer token");
        }
        String token = authorizationHeader.substring("Bearer ".length()).trim();
        if (token.isBlank()) {
            throw unauthorized("missing bearer token");
        }
        return parseAccessToken(token);
    }

    public CurrentUser parseAccessToken(String token) {
        if (token == null || token.isBlank()) {
            throw unauthorized("missing bearer token");
        }
        String[] segments = token.split("\\.", -1);
        if (segments.length != 3 || segments[0].isBlank() || segments[1].isBlank() || segments[2].isBlank()) {
            throw unauthorized("invalid access token");
        }

        JsonNode header = decodeJsonSegment(segments[0]);
        if (!"HS256".equals(header.path("alg").asText()) || !"JWT".equals(header.path("typ").asText())) {
            throw unauthorized("invalid access token");
        }

        String signedData = segments[0] + "." + segments[1];
        byte[] expectedSignature = hmacSha256(signedData);
        byte[] providedSignature = decodeCanonicalSignature(segments[2]);
        if (!MessageDigest.isEqual(expectedSignature, providedSignature)) {
            throw unauthorized("invalid access token");
        }

        JsonNode payload = decodeJsonSegment(segments[1]);
        long exp = requiredEpochSecond(payload, "exp");
        if (exp <= Instant.now().getEpochSecond()) {
            throw unauthorized("access token expired");
        }

        String userId = requiredText(payload, "sub");
        String username = requiredText(payload, "username");
        UserRole role;
        try {
            role = UserRole.from(requiredText(payload, "role"));
        } catch (IllegalArgumentException exception) {
            throw unauthorized("invalid access token");
        }
        return new CurrentUser(userId, username, role);
    }

    private JsonNode decodeJsonSegment(String segment) {
        try {
            return objectMapper.readTree(Base64.getUrlDecoder().decode(segment));
        } catch (Exception exception) {
            throw unauthorized("invalid access token");
        }
    }

    private byte[] decodeCanonicalSignature(String signatureSegment) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(signatureSegment);
            String canonical = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
            if (!canonical.equals(signatureSegment)) {
                throw unauthorized("invalid access token");
            }
            return decoded;
        } catch (JwtAuthenticationException exception) {
            throw exception;
        } catch (IllegalArgumentException exception) {
            throw unauthorized("invalid access token");
        }
    }

    private String requiredText(JsonNode payload, String fieldName) {
        JsonNode field = payload.get(fieldName);
        if (field == null || !field.isTextual() || field.asText().isBlank()) {
            throw unauthorized("invalid access token");
        }
        return field.asText();
    }

    private long requiredEpochSecond(JsonNode payload, String fieldName) {
        JsonNode field = payload.get(fieldName);
        if (field == null || !field.canConvertToLong()) {
            throw unauthorized("invalid access token");
        }
        return field.asLong();
    }

    private byte[] hmacSha256(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.getSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalStateException("failed to verify access token", exception);
        }
    }

    private JwtAuthenticationException unauthorized(String message) {
        return new JwtAuthenticationException(UNAUTHORIZED, message);
    }
}
