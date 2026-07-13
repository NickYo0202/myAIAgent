package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.example.agentplatform.domain.chat.ChatSessionState;
import com.example.agentplatform.domain.chat.ChatSummaryTask;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatSummaryProcessorTest {
    @Test
    void duplicateTaskIsAcknowledgedFromMysqlWatermarkWithoutCallingModel() {
        ChatPersistenceRepository repository = mock(ChatPersistenceRepository.class);
        RollingChatSummaryGenerator generator = mock(RollingChatSummaryGenerator.class);
        ChatSummaryTask task = new ChatSummaryTask("session-1", 20);
        when(repository.findSession("session-1")).thenReturn(Optional.of(state(4, 20, "已有摘要")));
        ChatSummaryProcessor processor = new ChatSummaryProcessor(repository, generator);

        assertTrue(processor.process(task));
        verify(generator, never()).generate(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void acknowledgesOnlyAfterSummaryWatermarkCasSucceeds() {
        ChatPersistenceRepository repository = mock(ChatPersistenceRepository.class);
        RollingChatSummaryGenerator generator = mock(RollingChatSummaryGenerator.class);
        ChatSummaryTask task = new ChatSummaryTask("session-1", 20);
        ChatSessionState state = state(4, 0, "旧摘要");
        List<ChatMessage> messages = List.of(message());
        when(repository.findSession("session-1")).thenReturn(Optional.of(state));
        when(repository.messagesForSummary(task, 0)).thenReturn(messages);
        when(generator.generate("旧摘要", messages)).thenReturn("新摘要");
        when(repository.completeSummary(task, 4, "新摘要")).thenReturn(false);
        ChatSummaryProcessor processor = new ChatSummaryProcessor(repository, generator);

        assertFalse(processor.process(task));
        verify(repository).completeSummary(task, 4, "新摘要");
    }

    private ChatSessionState state(long version, long summaryUpTo, String summary) {
        Instant now = Instant.now();
        return new ChatSessionState("session-1", "user-1", "title", summary, version, 41, 40,
                0, summaryUpTo, 20, 40, 40, 0, now, now, now);
    }

    private ChatMessage message() {
        return new ChatMessage("m-1", "user", "事实", 1, false, Map.of(), Instant.now());
    }
}
