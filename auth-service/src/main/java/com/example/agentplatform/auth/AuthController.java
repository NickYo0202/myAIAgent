package com.example.agentplatform.auth;

import com.example.agentplatform.common.web.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private final AuthService authService;

    AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    ApiResponse<UserResponse> register(@RequestBody RegisterRequest request) {
        return ApiResponse.success(authService.register(request));
    }

    @PostMapping("/login")
    ApiResponse<AuthTokens> login(@RequestBody LoginRequest request) {
        return ApiResponse.success(authService.login(request));
    }

    @PostMapping("/logout")
    ApiResponse<Void> logout(@RequestBody RefreshTokenRequest request) {
        authService.logout(request == null ? null : request.refreshToken());
        return ApiResponse.success(null);
    }

    @PostMapping("/refresh")
    ApiResponse<AuthTokens> refresh(@RequestBody RefreshTokenRequest request) {
        return ApiResponse.success(authService.refresh(request == null ? null : request.refreshToken()));
    }

    @GetMapping("/me")
    ApiResponse<UserResponse> me(@RequestHeader(value = "Authorization", required = false) String authorizationHeader) {
        return ApiResponse.success(authService.currentUser(authorizationHeader));
    }
}
