package com.example.agentplatform.config.chat;

import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.common.auth.JwtAuthenticationException;
import com.example.agentplatform.common.auth.JwtTokenParser;
import com.example.agentplatform.common.web.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

@Component
public class ChatAuthWebFilter implements WebFilter {
    private final JwtTokenParser jwtTokenParser;
    private final ObjectMapper objectMapper;

    public ChatAuthWebFilter(JwtTokenParser jwtTokenParser, ObjectMapper objectMapper) {
        this.jwtTokenParser = jwtTokenParser;
        this.objectMapper = objectMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!path.startsWith("/api/")) {
            return chain.filter(exchange);
        }
        try {
            CurrentUser currentUser = jwtTokenParser.parseBearerToken(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            if (path.startsWith("/api/admin/") && !currentUser.isAdmin()) {
                return writeError(exchange.getResponse(), HttpStatus.FORBIDDEN, "forbidden");
            }
            CurrentUserExchange.put(exchange, currentUser);
            return chain.filter(exchange);
        } catch (JwtAuthenticationException exception) {
            HttpStatus status = HttpStatus.resolve(exception.statusCode());
            return writeError(exchange.getResponse(), status == null ? HttpStatus.UNAUTHORIZED : status, exception.getMessage());
        }
    }

    private Mono<Void> writeError(ServerHttpResponse response, HttpStatus status, String message) {
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(ApiResponse.failure(message == null || message.isBlank() ? status.getReasonPhrase() : message));
        } catch (Exception exception) {
            bytes = ("{\"code\":-1,\"message\":\"" + status.getReasonPhrase() + "\",\"data\":null}").getBytes(StandardCharsets.UTF_8);
        }
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }
}
