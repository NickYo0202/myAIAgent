package com.example.agentplatform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth_service;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "auth.jwt.secret=test-secret-1234567890-test-secret-1234567890",
        "auth.jwt.access-token-ttl=PT15M",
        "auth.jwt.refresh-token-ttl=P7D"
})
@AutoConfigureMockMvc
class AuthServiceIntegrationTest {
    private static final String JWT_SECRET = "test-secret-1234567890-test-secret-1234567890";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DELETE FROM user_session");
        jdbcTemplate.execute("DELETE FROM user_account");
    }

    @Test
    void registerSuccess() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"Password123!","displayName":"Alice"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("alice"))
                .andExpect(jsonPath("$.data.displayName").value("Alice"))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
    }

    @Test
    void duplicateUsernameRejected() throws Exception {
        register("alice", "Password123!", "Alice");

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"Password123!","displayName":"Alice 2"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("username already exists"));
    }

    @Test
    void registerRejectsOverlongFields() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","password":"Password123!","displayName":"Alice"}
                                """.formatted("a".repeat(65))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("username must be at most 64 characters"));

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"Password123!","displayName":"%s"}
                                """.formatted("A".repeat(129))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("displayName must be at most 128 characters"));

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"%s","displayName":"Alice"}
                                """.formatted("p".repeat(129))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("password must be at most 128 characters"));
    }

    @Test
    void passwordStoredAsHash() throws Exception {
        register("alice", "Password123!", "Alice");

        String storedHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM user_account WHERE username = ?",
                String.class,
                "alice"
        );

        assertThat(storedHash).isNotBlank();
        assertThat(storedHash).isNotEqualTo("Password123!");
        assertThat(storedHash).startsWith("$2");
    }

    @Test
    void loginSuccess() throws Exception {
        register("alice", "Password123!", "Alice");

        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"Password123!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accessToken").isString())
                .andExpect(jsonPath("$.data.refreshToken").isString())
                .andExpect(jsonPath("$.data.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.data.user.username").value("alice"))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
        JsonNode tokenClaims = decodeJwtPayload(data.path("accessToken").asText());
        assertThat(tokenClaims.path("sub").asText()).isEqualTo(data.path("user").path("userId").asText());
        assertThat(tokenClaims.path("username").asText()).isEqualTo("alice");
        assertThat(tokenClaims.path("role").asText()).isEqualTo("USER");
        assertThat(tokenClaims.path("jti").asText()).isNotBlank();
        assertThat(tokenClaims.path("iat").asLong()).isPositive();
        assertThat(tokenClaims.path("exp").asLong()).isGreaterThan(tokenClaims.path("iat").asLong());
    }

    @Test
    void wrongPasswordRejected() throws Exception {
        register("alice", "Password123!", "Alice");

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"bad-password"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("invalid username or password"));
    }

    @Test
    void meWithoutTokenReturnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("missing bearer token"));
    }

    @Test
    void meWithInvalidTokenReturnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer not-a-valid-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("invalid access token"));
    }

    @Test
    void tamperedAccessTokenReturnsUnauthorized() throws Exception {
        register("alice", "Password123!", "Alice");
        String accessToken = loginAndReadTokens("alice", "Password123!").accessToken();
        String tampered = tamperSignatureWithEquivalentBase64UrlBits(accessToken);

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + tampered))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("invalid access token"));
    }

    @Test
    void expiredAccessTokenReturnsUnauthorized() throws Exception {
        register("alice", "Password123!", "Alice");
        String userId = readUserId("alice");
        Instant now = Instant.now();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userId);
        payload.put("username", "alice");
        payload.put("role", "USER");
        payload.put("jti", "expired-token");
        payload.put("type", "access");
        payload.put("iat", now.minusSeconds(120).getEpochSecond());
        payload.put("exp", now.minusSeconds(60).getEpochSecond());

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + signedJwt(Map.of("alg", "HS256", "typ", "JWT"), payload)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("access token expired"));
    }

    @Test
    void nonHs256JwtHeaderReturnsUnauthorized() throws Exception {
        register("alice", "Password123!", "Alice");
        String userId = readUserId("alice");
        Instant now = Instant.now();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userId);
        payload.put("username", "alice");
        payload.put("role", "USER");
        payload.put("jti", "bad-header-token");
        payload.put("type", "access");
        payload.put("iat", now.getEpochSecond());
        payload.put("exp", now.plusSeconds(300).getEpochSecond());

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + signedJwt(Map.of("alg", "none", "typ", "JWT"), payload)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("invalid access token"));
    }

    @Test
    void meWithValidTokenReturnsUser() throws Exception {
        register("alice", "Password123!", "Alice");
        String accessToken = loginAndReadTokens("alice", "Password123!").accessToken();

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("alice"))
                .andExpect(jsonPath("$.data.displayName").value("Alice"));
    }

    @Test
    void disabledUserCannotUseExistingAccessToken() throws Exception {
        register("alice", "Password123!", "Alice");
        String accessToken = loginAndReadTokens("alice", "Password123!").accessToken();
        jdbcTemplate.update("UPDATE user_account SET status = 'DISABLED' WHERE username = ?", "alice");

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("user is disabled"));
    }

    @Test
    void refreshSuccess() throws Exception {
        register("alice", "Password123!", "Alice");
        Tokens tokens = loginAndReadTokens("alice", "Password123!");

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(tokens.refreshToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accessToken").isString())
                .andExpect(jsonPath("$.data.refreshToken").isString())
                .andExpect(jsonPath("$.data.user.username").value("alice"));
    }

    @Test
    void refreshRotatesRefreshToken() throws Exception {
        register("alice", "Password123!", "Alice");
        Tokens tokens = loginAndReadTokens("alice", "Password123!");

        Tokens refreshed = refreshAndReadTokens(tokens.refreshToken());
        assertThat(refreshed.refreshToken()).isNotEqualTo(tokens.refreshToken());

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(tokens.refreshToken())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("refresh token is invalid or expired"));

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(refreshed.refreshToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    void expiredRefreshTokenRejected() throws Exception {
        register("alice", "Password123!", "Alice");
        Tokens tokens = loginAndReadTokens("alice", "Password123!");
        jdbcTemplate.update(
                "UPDATE user_session SET expires_at = ? WHERE user_id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)),
                readUserId("alice")
        );

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(tokens.refreshToken())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("refresh token is invalid or expired"));
    }

    @Test
    void logoutRevokesRefreshToken() throws Exception {
        register("alice", "Password123!", "Alice");
        Tokens tokens = loginAndReadTokens("alice", "Password123!");

        mockMvc.perform(post("/api/auth/logout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(tokens.refreshToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(tokens.refreshToken())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("refresh token is invalid or expired"));
    }

    @Test
    void logoutRequiresRefreshToken() throws Exception {
        mockMvc.perform(post("/api/auth/logout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("refreshToken is required"));
    }

    @Test
    void disabledUserCannotLogin() throws Exception {
        register("alice", "Password123!", "Alice");
        jdbcTemplate.update("UPDATE user_account SET status = 'DISABLED' WHERE username = ?", "alice");

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"Password123!"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("user is disabled"));
    }

    @Test
    void passwordChangeRevokesSessionsAndRequiresNewPassword() throws Exception {
        register("alice", "Password123!", "Alice");
        Tokens tokens = loginAndReadTokens("alice", "Password123!");

        mockMvc.perform(put("/api/users/me/password")
                        .header("Authorization", "Bearer " + tokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"oldPassword":"Password123!","newPassword":"NewPassword456!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"Password123!"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("invalid username or password"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","password":"NewPassword456!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(tokens.refreshToken())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("refresh token is invalid or expired"));
    }

    @Test
    void malformedJsonReturnsApiResponse() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("invalid request"));
    }

    private void register(String username, String password, String displayName) throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","password":"%s","displayName":"%s"}
                                """.formatted(username, password, displayName)))
                .andExpect(status().isOk());
    }

    private Tokens loginAndReadTokens(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","password":"%s"}
                                """.formatted(username, password)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode data = root.path("data");
        return new Tokens(data.path("accessToken").asText(), data.path("refreshToken").asText());
    }

    private Tokens refreshAndReadTokens(String refreshToken) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken":"%s"}
                                """.formatted(refreshToken)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode data = root.path("data");
        return new Tokens(data.path("accessToken").asText(), data.path("refreshToken").asText());
    }

    private JsonNode decodeJwtPayload(String jwt) throws Exception {
        String[] segments = jwt.split("\\.");
        assertThat(segments).hasSize(3);
        return objectMapper.readTree(Base64.getUrlDecoder().decode(segments[1]));
    }

    private String readUserId(String username) {
        return jdbcTemplate.queryForObject("SELECT user_id FROM user_account WHERE username = ?", String.class, username);
    }

    private String signedJwt(Map<String, Object> header, Map<String, Object> payload) throws Exception {
        String headerEncoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(objectMapper.writeValueAsBytes(header));
        String payloadEncoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(objectMapper.writeValueAsBytes(payload));
        String signedData = headerEncoded + "." + payloadEncoded;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(signedData.getBytes(StandardCharsets.UTF_8)));
        return signedData + "." + signature;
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

    private record Tokens(String accessToken, String refreshToken) {
    }
}
