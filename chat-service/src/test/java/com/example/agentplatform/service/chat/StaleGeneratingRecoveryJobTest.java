package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class StaleGeneratingRecoveryJobTest {
    @Test
    void marksGeneratingMessagesOlderThanFiveMinutesFailed() {
        ChatPersistenceRepository repository = mock(ChatPersistenceRepository.class);
        StaleGeneratingRecoveryJob job = new StaleGeneratingRecoveryJob(repository);
        Instant before = Instant.now();

        job.recover();

        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(repository).failStaleGenerating(cutoff.capture());
        long seconds = Duration.between(cutoff.getValue(), before).toSeconds();
        assertTrue(seconds >= 299 && seconds <= 301);
    }
}
