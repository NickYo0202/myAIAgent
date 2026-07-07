package com.example.agentplatform.common.auth;

import com.example.agentplatform.common.web.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

public class AuthHeaderFilter extends OncePerRequestFilter {
    private static final int FORBIDDEN = 403;
    private static final Set<String> PUBLIC_AUTH_PATHS = Set.of(
            "/api/auth/register",
            "/api/auth/login",
            "/api/auth/refresh",
            "/api/auth/logout"
    );

    private final JwtTokenParser tokenParser;
    private final ObjectMapper objectMapper;

    public AuthHeaderFilter(JwtTokenParser tokenParser, ObjectMapper objectMapper) {
        this.tokenParser = tokenParser;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        try {
            if (!isApiPath(request) || isPublicAuthPath(request)) {
                filterChain.doFilter(request, response);
                return;
            }

            CurrentUser currentUser = tokenParser.parseBearerToken(request.getHeader("Authorization"));
            CurrentUserContext.set(currentUser);
            if (isAdminPath(request) && !currentUser.isAdmin()) {
                writeError(response, FORBIDDEN, "forbidden");
                return;
            }

            filterChain.doFilter(request, response);
        } catch (JwtAuthenticationException exception) {
            writeError(response, exception.statusCode(), exception.getMessage());
        } finally {
            CurrentUserContext.clear();
        }
    }

    private boolean isApiPath(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/api/");
    }

    private boolean isPublicAuthPath(HttpServletRequest request) {
        return PUBLIC_AUTH_PATHS.contains(request.getRequestURI());
    }

    private boolean isAdminPath(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/api/admin/");
    }

    private void writeError(HttpServletResponse response, int statusCode, String message) throws IOException {
        response.setStatus(statusCode);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ApiResponse.failure(message));
    }
}
