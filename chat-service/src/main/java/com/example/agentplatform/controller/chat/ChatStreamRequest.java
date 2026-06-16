package com.example.agentplatform.controller.chat;

public record ChatStreamRequest(String sessionId, String content, String model, String streamId, Long lastEventId) {
}
