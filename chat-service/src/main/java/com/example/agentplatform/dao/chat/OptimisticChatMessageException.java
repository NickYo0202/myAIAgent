package com.example.agentplatform.dao.chat;

public class OptimisticChatMessageException extends RuntimeException {
    public OptimisticChatMessageException(String messageId, long expectedRevision) {
        super("chat message revision conflict: " + messageId + ", expectedRevision=" + expectedRevision);
    }
}
