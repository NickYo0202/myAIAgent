package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.ChatMessage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RollingChatSummaryGeneratorTest {
    @Test
    void fallsBackFromDeepseekToQwen() {
        ChatSummaryLlmClient client = mock(ChatSummaryLlmClient.class);
        when(client.summarize(org.mockito.ArgumentMatchers.eq("deepseek"), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Optional.empty());
        when(client.summarize(org.mockito.ArgumentMatchers.eq("qwen"), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Optional.of("Qwen 摘要"));
        RollingChatSummaryGenerator generator = new RollingChatSummaryGenerator(client);

        assertEquals("Qwen 摘要", generator.generate("旧摘要", List.of(message("新的事实"))));
    }

    @Test
    void usesDeterministicRuleAndLimitsSummaryToTwoThousandCharactersWhenModelsFail() {
        ChatSummaryLlmClient client = mock(ChatSummaryLlmClient.class);
        when(client.summarize(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Optional.empty());
        RollingChatSummaryGenerator generator = new RollingChatSummaryGenerator(client);

        String summary = generator.generate("x".repeat(1995), List.of(message("新的事实")));

        assertTrue(summary.contains("新的事实"));
        assertTrue(summary.length() <= 2000);
    }

    private ChatMessage message(String content) {
        return new ChatMessage("m-1", "user", content, 2, false, Map.of(), Instant.now());
    }
}
