package com.example.agentplatform.service.prompt;

public class PromptAccessDeniedException extends RuntimeException {
    public PromptAccessDeniedException(String message) {
        super(message);
    }
}
