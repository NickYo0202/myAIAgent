package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class ChatArchiveJob {
    private static final Logger log = LoggerFactory.getLogger(ChatArchiveJob.class);
    private final ChatPersistenceRepository repository;
    private final ChatPersistenceProperties properties;

    public ChatArchiveJob(ChatPersistenceRepository repository, ChatPersistenceProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Scheduled(cron = "${agent.chat.persistence.archive-cron:0 0 * * * *}")
    public void archive() {
        if (!properties.isArchiveEnabled()) {
            return;
        }
        int archived = repository.archiveEligibleBatch(Instant.now());
        if (archived > 0) {
            log.info("chat_archive_completed count={}", archived);
        }
    }
}
