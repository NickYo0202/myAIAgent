package com.example.agentplatform.dao.chat;

import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatArchiveRepositoryTest {
    @Test
    void idleThirtyDaySessionKeepsNewestTwentyEvenWhenHotCountIsBelowFiveHundred() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Instant now = Instant.parse("2026-07-13T00:00:00Z");
        when(mapper.lockArchiveCandidates(any(), eq(20))).thenReturn(List.of(
                candidate(3, 100, 100, 80, now.minus(31, ChronoUnit.DAYS))));
        when(mapper.archiveMessages(eq("session-1"), eq(80L), eq(1000), any())).thenReturn(80);
        when(mapper.deleteArchivedHotMessages("session-1", 80, 1000)).thenReturn(80);
        when(mapper.maxArchivedSequence("session-1")).thenReturn(80L);
        when(mapper.updateArchiveWatermark(eq("session-1"), eq(3L), eq(80L), eq(80L), any())).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertEquals(80, repository.archiveEligibleBatch(now));

        verify(mapper).archiveMessages(eq("session-1"), eq(80L), eq(1000), any());
    }

    @Test
    void archivesTerminalSummarizedMessagesAndKeepsNewestHundredForLargeActiveSession() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Instant now = Instant.parse("2026-07-13T00:00:00Z");
        when(mapper.lockArchiveCandidates(any(), eq(20))).thenReturn(List.of(candidate(10, 600, 600, 500, now)));
        when(mapper.archiveMessages(eq("session-1"), eq(500L), eq(1000), any())).thenReturn(500);
        when(mapper.deleteArchivedHotMessages("session-1", 500, 1000)).thenReturn(500);
        when(mapper.maxArchivedSequence("session-1")).thenReturn(500L);
        when(mapper.updateArchiveWatermark(eq("session-1"), eq(10L), eq(500L), eq(500L), any())).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertEquals(500, repository.archiveEligibleBatch(now));

        verify(mapper).archiveMessages(eq("session-1"), eq(500L), eq(1000), any());
        verify(mapper).updateArchiveWatermark("session-1", 10, 500, 500, Timestamp.from(now));
    }

    @Test
    void requestsSummaryAndSkipsArchiveWhenSummaryWatermarkDoesNotCoverTarget() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        Instant now = Instant.parse("2026-07-13T00:00:00Z");
        when(mapper.lockArchiveCandidates(any(), eq(20))).thenReturn(List.of(candidate(10, 600, 600, 400, now)));
        when(mapper.raiseSummaryRequested("session-1", 10, 500)).thenReturn(1);
        ChatPersistenceRepository repository = new ChatPersistenceRepository(mapper);

        assertEquals(0, repository.archiveEligibleBatch(now));

        verify(mapper).raiseSummaryRequested("session-1", 10, 500);
        verify(mapper, never()).archiveMessages(any(), any(Long.class), any(Integer.class), any());
    }

    private Map<String, Object> candidate(long version, long lastSequence, long hotCount,
                                          long summaryUpTo, Instant lastActivity) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "session-1");
        row.put("version", version);
        row.put("last_message_sequence", lastSequence);
        row.put("hot_message_count", hotCount);
        row.put("summary_up_to_sequence", summaryUpTo);
        row.put("last_activity_time", Timestamp.from(lastActivity));
        return row;
    }
}
