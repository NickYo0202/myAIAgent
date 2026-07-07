package com.example.agentplatform;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "auth.jwt.secret=test-secret-1234567890-test-secret-1234567890")
@AutoConfigureMockMvc
class ImageAuthFeatureTest {
    private static final String JWT_SECRET = "test-secret-1234567890-test-secret-1234567890";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ImageModelClient imageModelClient;

    @Test
    void generateRequiresBearerToken() throws Exception {
        mockMvc.perform(post("/api/images/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("prompt", "test"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1));
    }

    @Test
    void generateAcceptsValidBearerToken() throws Exception {
        when(imageModelClient.generate("test", 0, 0)).thenReturn(Optional.of("https://example.test/image.png"));

        mockMvc.perform(post("/api/images/generate")
                        .header("Authorization", "Bearer " + token("user-a", "alice", "USER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("prompt", "test"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.userId").value("user-a"))
                .andExpect(jsonPath("$.data.imageUrl").value("https://example.test/image.png"));
    }

    private String token(String userId, String username, String role) throws Exception {
        String header = objectMapper.writeValueAsString(Map.of("alg", "HS256", "typ", "JWT"));
        String payload = objectMapper.writeValueAsString(Map.of(
                "sub", userId,
                "username", username,
                "role", role,
                "jti", "jti-" + userId,
                "iat", Instant.now().getEpochSecond(),
                "exp", Instant.now().plusSeconds(600).getEpochSecond()
        ));
        String unsigned = base64Url(header) + "." + base64Url(payload);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return unsigned + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(unsigned.getBytes(StandardCharsets.UTF_8)));
    }

    private String base64Url(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
