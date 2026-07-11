package com.example.agentplatform.common.auth;

public class JwtAuthenticationException extends RuntimeException {
    private final int statusCode;

    public JwtAuthenticationException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int statusCode() {
        return statusCode;
    }
}
