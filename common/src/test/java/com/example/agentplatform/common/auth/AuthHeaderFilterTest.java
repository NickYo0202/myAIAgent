package com.example.agentplatform.common.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AuthHeaderFilterTest {
    private static final String SECRET = "test-secret-1234567890-test-secret-1234567890";

    private ObjectMapper objectMapper;
    private AuthHeaderFilter filter;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        JwtAuthProperties properties = new JwtAuthProperties();
        properties.setSecret(SECRET);
        filter = new AuthHeaderFilter(new JwtTokenParser(objectMapper, properties), objectMapper);
        CurrentUserContext.clear();
    }

    @Test
    void protectedApiWithoutTokenReturnsUnauthorized() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat/session");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(responseJson(response).path("code").asInt()).isEqualTo(-1);
        assertThat(responseJson(response).path("message").asText()).isEqualTo("missing bearer token");
        assertThat(chain.getRequest()).isNull();
        assertThat(CurrentUserContext.currentUser()).isEmpty();
    }

    @Test
    void protectedApiWithInvalidTokenReturnsUnauthorized() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat/session");
        request.addHeader("Authorization", "Bearer not-a-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(responseJson(response).path("code").asInt()).isEqualTo(-1);
        assertThat(chain.getRequest()).isNull();
        assertThat(CurrentUserContext.currentUser()).isEmpty();
    }

    @Test
    void protectedApiWithExpiredTokenReturnsUnauthorized() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat/session");
        request.addHeader("Authorization", "Bearer " + signedJwt("user-1", "alice", "USER", Instant.now().minusSeconds(1)));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(responseJson(response).path("message").asText()).isEqualTo("access token expired");
        assertThat(chain.getRequest()).isNull();
        assertThat(CurrentUserContext.currentUser()).isEmpty();
    }

    @Test
    void userCannotAccessAdminApi() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/admin/memory/users/user-1");
        request.addHeader("Authorization", "Bearer " + signedJwt("user-1", "alice", "USER", Instant.now().plusSeconds(300)));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(responseJson(response).path("code").asInt()).isEqualTo(-1);
        assertThat(responseJson(response).path("message").asText()).isEqualTo("forbidden");
        assertThat(chain.getRequest()).isNull();
        assertThat(CurrentUserContext.currentUser()).isEmpty();
    }

    @Test
    void publicAuthPathDoesNotRequireToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(CurrentUserContext.currentUser()).isEmpty();
    }

    @Test
    void setsCurrentUserForProtectedApiAndClearsAfterRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat/session");
        request.addHeader("Authorization", "Bearer " + signedJwt("user-1", "alice", "ADMIN", Instant.now().plusSeconds(300)));
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (servletRequest, servletResponse) -> {
            CurrentUser currentUser = CurrentUserContext.requireCurrentUser();
            assertThat(currentUser.userId()).isEqualTo("user-1");
            assertThat(currentUser.username()).isEqualTo("alice");
            assertThat(currentUser.role()).isEqualTo(UserRole.ADMIN);
        };

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(CurrentUserContext.currentUser()).isEmpty();
    }

    private JsonNode responseJson(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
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
}
