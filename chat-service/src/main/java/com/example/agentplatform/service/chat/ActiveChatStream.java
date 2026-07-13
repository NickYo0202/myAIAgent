package com.example.agentplatform.service.chat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public record ActiveChatStream(String sessionId,
                               String userId,
                               String userMessageId,
                               String assistantMessageId,
                               StringBuilder answer,
                               AtomicBoolean cancelled,
                               AtomicBoolean saved,
                               Map<String, Object> metrics) {
    public ActiveChatStream(String sessionId, String userId, String userMessageId, StringBuilder answer,
                            AtomicBoolean cancelled, AtomicBoolean saved, Map<String, Object> metrics) {
        this(sessionId, userId, userMessageId, null, answer, cancelled, saved, metrics);
    }
}
