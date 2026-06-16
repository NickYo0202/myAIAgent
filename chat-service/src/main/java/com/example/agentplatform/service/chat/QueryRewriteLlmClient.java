package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.ChatMessage;

import java.util.List;
import java.util.Optional;

public interface QueryRewriteLlmClient {
    Optional<QueryRewriteModelResult> rewrite(String provider, String userQuery, List<ChatMessage> recentMessages, String summary);
}
