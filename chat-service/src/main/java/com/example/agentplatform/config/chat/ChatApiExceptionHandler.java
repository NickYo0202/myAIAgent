package com.example.agentplatform.config.chat;

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.dao.chat.OptimisticChatMessageException;
import com.example.agentplatform.dao.chat.OptimisticChatSessionException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(basePackages = "com.example.agentplatform.controller.chat")
public class ChatApiExceptionHandler {
    @ExceptionHandler({OptimisticChatSessionException.class, OptimisticChatMessageException.class})
    public ResponseEntity<ApiResponse<Void>> optimisticConflict(RuntimeException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.failure(exception.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiResponse<Void>> status(ResponseStatusException exception) {
        String message = exception.getReason() == null || exception.getReason().isBlank()
                ? HttpStatus.valueOf(exception.getStatusCode().value()).getReasonPhrase()
                : exception.getReason();
        return ResponseEntity.status(exception.getStatusCode()).body(ApiResponse.failure(message));
    }
}
