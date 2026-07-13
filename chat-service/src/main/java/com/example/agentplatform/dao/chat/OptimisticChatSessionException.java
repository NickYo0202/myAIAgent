package com.example.agentplatform.dao.chat;

public class OptimisticChatSessionException extends RuntimeException {
    public OptimisticChatSessionException(String sessionId) {
        super("chat session version conflict: " + sessionId);
    }
}
