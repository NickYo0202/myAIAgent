package com.example.agentplatform.auth;

import com.example.agentplatform.common.web.ApiResponse;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/users/me")
class UserController {
    private final AuthService authService;

    UserController(AuthService authService) {
        this.authService = authService;
    }

    @PutMapping
    ApiResponse<UserResponse> updateProfile(
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            @RequestBody UpdateProfileRequest request
    ) {
        return ApiResponse.success(authService.updateDisplayName(authorizationHeader, request));
    }

    @PutMapping("/password")
    ApiResponse<Void> updatePassword(
            @RequestHeader(value = "Authorization", required = false) String authorizationHeader,
            @RequestBody ChangePasswordRequest request
    ) {
        authService.changePassword(authorizationHeader, request);
        return ApiResponse.success(null);
    }
}
