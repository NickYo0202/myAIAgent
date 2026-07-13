package com.example.agentplatform.dao.chat;

import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.example.agentplatform.domain.chat.ChatMessagePage;
import com.example.agentplatform.domain.chat.ChatSessionState;
import com.example.agentplatform.domain.chat.ChatSummaryTask;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatPersistenceRepositoryTest {
    @Test
    void historyPageMergesHotAndArchiveRowsWithoutDuplicateAndReturnsAscendingItems() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Map<String, Object> newest = messageRow();
        newest.put("sequence_no", 5L);
        Map<String, Object> middle = new LinkedHashMap<>(messageRow());
        middle.put("id", "message-4");
        middle.put("sequence_no", 4L);
        Map<String, Object> older = new LinkedHashMap<>(messageRow());
        older.put("id", "message-3");
        older.put("sequence_no", 3L);
        when(mapper.loadUnifiedMessagePage("session-1", Long.MAX_VALUE, 3))
                .thenReturn(java.util.List.of(newest, middle, older));
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        ChatMessagePage page = repository.messagePage("session-1", null, 2);

        assertEquals(java.util.List.of(4L, 5L), page.items().stream().map(ChatMessage::sequenceNo).toList());
        assertEquals(4L, page.nextBeforeSequence());
        assertEquals(true, page.hasMore());
    }

    @Test
    void requestsSummaryWhenCandidateHasTwentyMessagesAndKeepsNewestTwentyRaw() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("version", 7L);
        candidate.put("candidate_up_to", 80L);
        candidate.put("candidate_count", 20L);
        candidate.put("candidate_tokens", 100L);
        when(mapper.findSummaryCandidate("session-1")).thenReturn(candidate);
        when(mapper.raiseSummaryRequested("session-1", 7, 80)).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        Optional<ChatSummaryTask> task = repository.requestSummaryIfEligible("session-1");

        assertEquals(Optional.of(new ChatSummaryTask("session-1", 80)), task);
        verify(mapper).raiseSummaryRequested("session-1", 7, 80);
    }

    @Test
    void doesNotRequestSummaryBelowBothMessageAndTokenThresholds() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("version", 7L);
        candidate.put("candidate_up_to", 80L);
        candidate.put("candidate_count", 19L);
        candidate.put("candidate_tokens", 5999L);
        when(mapper.findSummaryCandidate("session-1")).thenReturn(candidate);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertEquals(Optional.empty(), repository.requestSummaryIfEligible("session-1"));
        verify(mapper, never()).raiseSummaryRequested(any(), anyLong(), anyLong());
    }

    @Test
    void requestsSummaryWhenEstimatedTokensReachSixThousandBeforeTwentyMessages() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("version", 7L);
        candidate.put("candidate_up_to", 15L);
        candidate.put("candidate_count", 15L);
        candidate.put("candidate_tokens", 6000L);
        when(mapper.findSummaryCandidate("session-1")).thenReturn(candidate);
        when(mapper.raiseSummaryRequested("session-1", 7, 15)).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertEquals(Optional.of(new ChatSummaryTask("session-1", 15)),
                repository.requestSummaryIfEligible("session-1"));
    }

    @Test
    void generatingAssistantIsCreatedBeforeStreamingAndUpdatedByRevisionCas() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("session-1")).thenReturn(sessionRow(3, 7));
        when(mapper.advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(3L), any())).thenReturn(1);
        when(mapper.updateGeneratingSnapshot(eq("assistant-1"), eq(0L), eq("部分回答"), eq(2), any())).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        ChatMessage generating = repository.createGenerating(new AppendChatMessageCommand(
                "session-1", "user-1", "assistant", "", 0, null, "user-message", Map.of(),
                Instant.parse("2026-07-13T00:00:00Z")
        ));
        ArgumentCaptor<ChatMessageInsert> insert = ArgumentCaptor.forClass(ChatMessageInsert.class);
        verify(mapper).insertMessage(insert.capture());
        assertEquals("GENERATING", insert.getValue().status());
        assertEquals("", insert.getValue().content());

        when(mapper.updateGeneratingSnapshot(eq(generating.id()), eq(0L), eq("部分回答"), eq(2), any())).thenReturn(1);
        assertEquals(1L, repository.updateGeneratingSnapshot(generating.id(), 0, "部分回答", 2));
    }

    @Test
    void generatingAssistantCanOnlyEnterKnownTerminalStatus() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertThrows(IllegalArgumentException.class,
                () -> repository.finishGenerating("message-1", 0, "answer", 1, "GENERATING", Map.of()));
        when(mapper.finishGenerating(eq("message-1"), eq(0L), eq("answer"), eq(1), eq("FAILED"), anyString(), any()))
                .thenReturn(1);
        assertEquals(1L, repository.finishGenerating("message-1", 0, "answer", 1, "FAILED", Map.of()));
    }

    @Test
    void findSessionReturnsEmptyWithoutCreatingMissingSession() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("missing")).thenReturn(null);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        Optional<ChatSessionState> session = repository.findSession("missing");

        assertEquals(Optional.empty(), session);
        verify(mapper, never()).insertEnterpriseSession(any(), any(), any(), any());
    }

    @Test
    void appendCompletedMessageClaimsSequenceWithVersionAndInsertsOneRow() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("session-1")).thenReturn(sessionRow(3, 7));
        when(mapper.findMessageByClientId("session-1", "client-1")).thenReturn(null);
        when(mapper.advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(3L), any())).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        ChatMessage message = repository.appendCompleted(new AppendChatMessageCommand(
                "session-1", "user-1", "user", "你好", 1,
                "client-1", null, Map.of(), Instant.parse("2026-07-13T00:00:00Z")
        ));

        assertEquals(7L, message.sequenceNo());
        assertEquals("COMPLETED", message.status());
        ArgumentCaptor<ChatMessageInsert> insert = ArgumentCaptor.forClass(ChatMessageInsert.class);
        verify(mapper).insertMessage(insert.capture());
        assertEquals("session-1", insert.getValue().sessionId());
        assertEquals(7L, insert.getValue().sequenceNo());
    }

    @Test
    void appendCompletedMessageReloadsAndRetriesVersionConflict() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("session-1"))
                .thenReturn(sessionRow(3, 7))
                .thenReturn(sessionRow(4, 7));
        when(mapper.advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(3L), any())).thenReturn(0);
        when(mapper.advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(4L), any())).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        ChatMessage message = repository.appendCompleted(new AppendChatMessageCommand(
                "session-1", "user-1", "user", "重试", 1,
                null, null, Map.of(), Instant.parse("2026-07-13T00:00:00Z")
        ));

        assertEquals(7L, message.sequenceNo());
        verify(mapper).advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(3L), any());
        verify(mapper).advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(4L), any());
    }

    @Test
    void appendReturnsConflictAfterThreeVersionAttempts() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("session-1")).thenReturn(sessionRow(3, 7));
        when(mapper.advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(3L), any())).thenReturn(0);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertThrows(OptimisticChatSessionException.class, () -> repository.appendCompleted(
                new AppendChatMessageCommand("session-1", "user-1", "user", "conflict", 1,
                        null, null, Map.of(), Instant.now())));

        verify(mapper, org.mockito.Mockito.times(3))
                .advanceSessionForAppend(eq("session-1"), eq("user-1"), eq(3L), any());
    }

    @Test
    void appendCompletedMessageReturnsExistingClientMessageWithoutAppendingAgain() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("session-1")).thenReturn(sessionRow(3, 8));
        when(mapper.findMessageByClientId("session-1", "client-1")).thenReturn(messageRow());
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        ChatMessage message = repository.appendCompleted(new AppendChatMessageCommand(
                "session-1", "user-1", "user", "重复请求", 2,
                "client-1", null, Map.of(), Instant.parse("2026-07-13T00:00:01Z")
        ));

        assertEquals("message-1", message.id());
        assertEquals(7L, message.sequenceNo());
        verify(mapper, never()).advanceSessionForAppend(any(), any(), anyLong(), any());
        verify(mapper, never()).insertMessage(any());
    }

    @Test
    void ensureSessionCreatesMissingSessionAndReturnsMysqlState() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.findSession("session-1"))
                .thenReturn(null)
                .thenReturn(sessionRow(0, 1));
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        ChatSessionState session = repository.ensureSession("session-1", "新会话", "user-1");

        assertEquals("session-1", session.id());
        assertEquals("user-1", session.userId());
        assertEquals(0L, session.version());
        verify(mapper).insertEnterpriseSession(eq("session-1"), eq("user-1"), eq("新会话"), any());
    }

    @Test
    void recentMessagesAreLoadedInConversationOrder() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Map<String, Object> first = messageRow();
        Map<String, Object> second = new LinkedHashMap<>(messageRow());
        second.put("id", "message-2");
        second.put("sequence_no", 8L);
        when(mapper.loadRecentMessages("session-1", 20)).thenReturn(java.util.List.of(first, second));
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        java.util.List<ChatMessage> messages = repository.recentMessages("session-1", 20);

        assertEquals(java.util.List.of(7L, 8L), messages.stream().map(ChatMessage::sequenceNo).toList());
    }

    private Map<String, Object> sessionRow(long version, long nextSequence) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "session-1");
        row.put("user_id", "user-1");
        row.put("version", version);
        row.put("next_message_sequence", nextSequence);
        return row;
    }

    private Map<String, Object> messageRow() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "message-1");
        row.put("role", "user");
        row.put("content", "你好");
        row.put("token_count", 1);
        row.put("metadata", "{}");
        row.put("sequence_no", 7L);
        row.put("status", "COMPLETED");
        row.put("client_message_id", "client-1");
        row.put("reply_to_message_id", null);
        row.put("content_revision", 0L);
        row.put("create_time", Timestamp.from(Instant.parse("2026-07-13T00:00:00Z")));
        row.put("update_time", Timestamp.from(Instant.parse("2026-07-13T00:00:00Z")));
        return row;
    }
}
