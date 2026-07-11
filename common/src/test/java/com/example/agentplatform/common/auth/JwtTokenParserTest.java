package com.example.agentplatform.common.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenParserTest {
    private static final String SECRET = "test-secret-1234567890-test-secret-1234567890";

    private ObjectMapper objectMapper;
    private JwtTokenParser parser;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        JwtAuthProperties properties = new JwtAuthProperties();
        properties.setSecret(SECRET);
        parser = new JwtTokenParser(objectMapper, properties);
    }

    @Test
    void parsesBearerTokenIntoCurrentUser() throws Exception {
        String token = signedJwt("user-1", "alice", "ADMIN", Instant.now().plusSeconds(300));

        CurrentUser user = parser.parseBearerToken("Bearer " + token);

        assertThat(user.userId()).isEqualTo("user-1");
        assertThat(user.username()).isEqualTo("alice");
        assertThat(user.role()).isEqualTo(UserRole.ADMIN);
        assertThat(user.isAdmin()).isTrue();
    }

    @Test
    void rejectsInvalidToken() {
        assertThatThrownBy(() -> parser.parseBearerToken("Bearer not-a-token"))
                .isInstanceOf(JwtAuthenticationException.class)
                .hasMessage("invalid access token");
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        String token = signedJwt("user-1", "alice", "USER", Instant.now().minusSeconds(1));

        assertThatThrownBy(() -> parser.parseBearerToken("Bearer " + token))
                .isInstanceOf(JwtAuthenticationException.class)
                .hasMessage("access token expired");
    }

    @Test
    void rejectsNonCanonicalSignatureEncoding() throws Exception {
        String token = signedJwt("user-1", "alice", "USER", Instant.now().plusSeconds(300));

        assertThatThrownBy(() -> parser.parseBearerToken("Bearer " + tamperSignatureWithEquivalentBase64UrlBits(token)))
                .isInstanceOf(JwtAuthenticationException.class)
                .hasMessage("invalid access token");
    }

    @Test
    void roleParserSupportsKnownAndFutureRoles() {
        assertThat(UserRole.from("admin")).isEqualTo(UserRole.ADMIN);
        assertThat(UserRole.from("USER")).isEqualTo(UserRole.USER);
        assertThat(UserRole.from("auditor").value()).isEqualTo("AUDITOR");
        assertThat(UserRole.from("auditor").isAdmin()).isFalse();
    }

    private String signedJwt(String userId, String username, String role, Instant expiresAt) throws Exception {
        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userId);
        payload.put("username", username);
        payload.put("role", role);
        payload.put("jti", "test-jti");
        payload.put("iat", Instant.now().getEpochSecond());
        payload.put("exp", expiresAt.getEpochSecond());
        String headerEncoded = base64Json(header);
        String payloadEncoded = base64Json(payload);
        String signedData = headerEncoded + "." + payloadEncoded;
        return signedData + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256(signedData));
    }

    private String base64Json(Object value) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(objectMapper.writeValueAsBytes(value));
    }

    private byte[] hmacSha256(String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }

    private String tamperSignatureWithEquivalentBase64UrlBits(String token) {
        String[] segments = token.split("\\.");
        assertThat(segments).hasSize(3);
        String signature = segments[2];
        int lastIndex = base64UrlIndex(signature.charAt(signature.length() - 1));
        int tamperedIndex = (lastIndex & ~0b11) | ((lastIndex + 1) & 0b11);
        char tamperedChar = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
                .charAt(tamperedIndex);
        assertThat(tamperedChar).isNotEqualTo(signature.charAt(signature.length() - 1));
        segments[2] = signature.substring(0, signature.length() - 1) + tamperedChar;
        return String.join(".", segments);
    }

    private int base64UrlIndex(char value) {
        int index = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".indexOf(value);
        assertThat(index).isGreaterThanOrEqualTo(0);
        return index;
    }
}
