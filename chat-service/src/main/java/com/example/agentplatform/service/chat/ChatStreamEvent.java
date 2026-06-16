package com.example.agentplatform.service.chat;

import java.util.Map;

public record ChatStreamEvent(long id, ChatStreamEventType type, Map<String, Object> data) {
}
