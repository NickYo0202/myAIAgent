package com.example.agentplatform.domain.chat;

import java.util.List;

public record ChatMessagePage(List<ChatMessage> items, Long nextBeforeSequence, boolean hasMore) {
}
