package com.example.agentplatform.controller.prompt;

import com.example.agentplatform.config.prompt.PromptAuthConfiguration;
import com.example.agentplatform.service.prompt.PromptAccessDeniedException;
import com.example.agentplatform.service.prompt.PromptService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(
        controllers = {PromptController.class, PromptAdminController.class},
        properties = "auth.jwt.secret=test-secret-1234567890-test-secret-1234567890"
)
@Import(PromptAuthConfiguration.class)
class PromptAuthFeatureTest {
    private static final String JWT_SECRET = "test-secret-1234567890-test-secret-1234567890";

    @Autowired
    private org.springframework.test.web.servlet.MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private PromptService promptService;

    @Test
    void templatesRequireBearerToken() throws Exception {
        mockMvc.perform(get("/api/prompts/templates"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(-1));
    }

    @Test
    void userCannotAccessAdminPromptApi() throws Exception {
        mockMvc.perform(get("/api/admin/prompts/templates")
                        .header("Authorization", "Bearer " + token("user-a", "alice", "USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(-1));
    }

    @Test
    void adminCanAccessPromptTemplates() throws Exception {
        when(promptService.adminTemplates(isNull(), isNull())).thenReturn(List.of());

        mockMvc.perform(get("/api/admin/prompts/templates")
                        .header("Authorization", "Bearer " + token("admin-a", "root", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    void crossOwnerPromptAccessReturnsForbidden() throws Exception {
        when(promptService.detail(eq("user-a"), eq("template-b")))
                .thenThrow(new PromptAccessDeniedException("forbidden"));

        mockMvc.perform(get("/api/prompts/templates/template-b")
                        .header("Authorization", "Bearer " + token("user-a", "alice", "USER")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value("forbidden"));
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
