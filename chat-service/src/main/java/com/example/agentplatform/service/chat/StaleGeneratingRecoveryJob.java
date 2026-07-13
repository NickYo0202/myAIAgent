package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Component
public class StaleGeneratingRecoveryJob {
    private static final Logger log = LoggerFactory.getLogger(StaleGeneratingRecoveryJob.class);
    private final ChatPersistenceRepository repository;

    public StaleGeneratingRecoveryJob(ChatPersistenceRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelayString = "${agent.chat.persistence.recovery-interval-ms:60000}")
    public void recover() {
        int recovered = repository.failStaleGenerating(Instant.now().minus(5, ChronoUnit.MINUTES));
        if (recovered > 0) {
            log.warn("chat_stream_stale_recovered count={}", recovered);
        }
    }
}
