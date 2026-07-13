package com.example.agentplatform.controller.chat;

public record ChatStreamRequest(String sessionId, String content, String model, String streamId, Long lastEventId,
                                String clientMessageId) {
    public ChatStreamRequest(String sessionId, String content, String model, String streamId, Long lastEventId) {
        this(sessionId, content, model, streamId, lastEventId, null);
    }
}
