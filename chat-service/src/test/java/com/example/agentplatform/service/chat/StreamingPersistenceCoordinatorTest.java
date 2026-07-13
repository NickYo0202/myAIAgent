package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.domain.chat.ChatMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StreamingPersistenceCoordinatorTest {
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void shutdown() {
        scheduler.shutdownNow();
    }

    @Test
    void flushesFullSnapshotWhenOneKilobyteThresholdIsReachedWithoutDuplicateAppend() {
        ChatPersistenceRepository repository = mock(ChatPersistenceRepository.class);
        when(repository.updateGeneratingSnapshot("assistant-1", 0, "回答内容", 2)).thenReturn(1L);
        when(repository.finishGenerating(eq("assistant-1"), eq(1L), eq("回答内容"), eq(2), eq("COMPLETED"), eq(Map.of())))
                .thenReturn(2L);
        StreamingPersistenceCoordinator coordinator = new StreamingPersistenceCoordinator(
                repository, scheduler, Duration.ofHours(1), 4);
        coordinator.register(generatingMessage());

        coordinator.onSnapshot("assistant-1", "回答内容");
        coordinator.complete("assistant-1", "回答内容", "COMPLETED", Map.of());

        verify(repository).updateGeneratingSnapshot("assistant-1", 0, "回答内容", 2);
        verify(repository).finishGenerating("assistant-1", 1, "回答内容", 2, "COMPLETED", Map.of());
    }

    @Test
    void flushesLatestFullSnapshotAfterInterval() {
        ChatPersistenceRepository repository = mock(ChatPersistenceRepository.class);
        when(repository.updateGeneratingSnapshot("assistant-1", 0, "部分", 1)).thenReturn(1L);
        StreamingPersistenceCoordinator coordinator = new StreamingPersistenceCoordinator(
                repository, scheduler, Duration.ofMillis(50), 1024);
        coordinator.register(generatingMessage());

        coordinator.onSnapshot("assistant-1", "部分");

        verify(repository, timeout(500)).updateGeneratingSnapshot("assistant-1", 0, "部分", 1);
    }

    private ChatMessage generatingMessage() {
        Instant now = Instant.parse("2026-07-13T00:00:00Z");
        return new ChatMessage("assistant-1", "assistant", "", 0, false, Map.of(), now,
                2, "GENERATING", null, "user-1", 0, now);
    }
}
