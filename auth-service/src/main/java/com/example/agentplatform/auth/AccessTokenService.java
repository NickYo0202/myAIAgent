package com.example.agentplatform.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
class AccessTokenService {
    private final ObjectMapper objectMapper;
    private final AuthProperties authProperties;

    AccessTokenService(ObjectMapper objectMapper, AuthProperties authProperties) {
        this.objectMapper = objectMapper;
        this.authProperties = authProperties;
    }

    String createAccessToken(UserAccount userAccount, Instant now) {
        Instant expiresAt = now.plus(authProperties.getAccessTokenTtl());
        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userAccount.userId());
        payload.put("username", userAccount.username());
        payload.put("role", userAccount.role());
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("type", "access");
        payload.put("iat", now.getEpochSecond());
        payload.put("exp", expiresAt.getEpochSecond());
        return encode(header, payload);
    }

    AccessTokenClaims parseAccessToken(String token) {
        if (token == null || token.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "missing bearer token");
        }
        String[] segments = token.split("\\.");
        if (segments.length != 3) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
        JsonNode header = decodeJsonSegment(segments[0]);
        if (!"HS256".equals(header.path("alg").asText()) || !"JWT".equals(header.path("typ").asText())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
        String signedData = segments[0] + "." + segments[1];
        byte[] actualSignature = hmacSha256Bytes(signedData);
        byte[] providedSignature = decodeCanonicalSignature(segments[2]);
        if (!MessageDigest.isEqual(actualSignature, providedSignature)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
        JsonNode payload = decodeJsonSegment(segments[1]);
        if (!"access".equals(payload.path("type").asText())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
        long exp = payload.path("exp").asLong(0);
        if (exp <= Instant.now().getEpochSecond()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "access token expired");
        }
        String userId = payload.path("sub").asText("");
        if (userId.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
        return new AccessTokenClaims(userId);
    }

    private String encode(Map<String, Object> header, Map<String, Object> payload) {
        try {
            String headerEncoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(objectMapper.writeValueAsBytes(header));
            String payloadEncoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(objectMapper.writeValueAsBytes(payload));
            String signedData = headerEncoded + "." + payloadEncoded;
            return signedData + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256Bytes(signedData));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("failed to serialize access token", exception);
        }
    }

    private JsonNode decodeJsonSegment(String segment) {
        try {
            return objectMapper.readTree(Base64.getUrlDecoder().decode(segment));
        } catch (Exception exception) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
    }

    private byte[] decodeCanonicalSignature(String signatureSegment) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(signatureSegment);
            String canonical = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
            if (!canonical.equals(signatureSegment)) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
            }
            return decoded;
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid access token");
        }
    }

    private byte[] hmacSha256Bytes(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(authProperties.getSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalStateException("failed to sign access token", exception);
        }
    }

    record AccessTokenClaims(String userId) {
    }
}
