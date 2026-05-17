package com.example.agentplatform.bootstrap;

import com.example.agentplatform.common.web.ApiResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class AuthApplication {
    public static void main(String[] args) {
        SpringApplication.run(AuthApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/auth")
class AuthController {
    @PostMapping("/login")
    ApiResponse<LoginResponse> login(@RequestBody LoginRequest request) {
        String token = "dev-token-" + UUID.randomUUID();
        return ApiResponse.success(new LoginResponse(token, request.username(), "ADMIN", Instant.now().plusSeconds(7200)));
    }

    @GetMapping("/me")
    ApiResponse<Map<String, String>> me(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return ApiResponse.success(Map.of(
                "username", "dev-admin",
                "role", "ADMIN",
                "auth", authorization == null ? "anonymous" : "token"
        ));
    }
}

record LoginRequest(String username, String password) {
}

record LoginResponse(String token, String username, String role, Instant expiresAt) {
}
