package com.example.agentplatform.service.chat;

import java.util.Optional;

public interface ChatSummaryLlmClient {
    Optional<String> summarize(String provider, String prompt);
}
