package com.example.agentplatform.service.chat;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.domain.chat.ChatSummaryTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class ChatSummaryTaskPublisher {
    private static final Logger log = LoggerFactory.getLogger(ChatSummaryTaskPublisher.class);
    private final ChatPersistenceRepository repository;
    private final StringRedisTemplate redisTemplate;
    private final ChatPersistenceProperties persistenceProperties;
    private final AgentRedisProperties redisProperties;
    private final AgentRedisKeys keys;

    public ChatSummaryTaskPublisher(ChatPersistenceRepository repository,
                                    ObjectProvider<StringRedisTemplate> redisTemplate,
                                    ChatPersistenceProperties persistenceProperties,
                                    AgentRedisProperties redisProperties) {
        this.repository = repository;
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.persistenceProperties = persistenceProperties;
        this.redisProperties = redisProperties;
        this.keys = new AgentRedisKeys(redisProperties.getEnv());
    }

    public void requestIfEligible(String sessionId) {
        if (!persistenceProperties.isSummaryEnabled()) {
            return;
        }
        repository.requestSummaryIfEligible(sessionId).ifPresent(this::publish);
    }

    public boolean publish(ChatSummaryTask task) {
        if (!redisAvailable()) {
            return false;
        }
        try {
            redisTemplate.opsForStream().add(keys.chatSummaryTasks(), Map.of(
                    "sessionId", task.sessionId(),
                    "upToSequence", Long.toString(task.upToSequence())
            ));
            return true;
        } catch (Exception exception) {
            log.warn("chat_summary_publish_failed sessionId={} upToSequence={}",
                    task.sessionId(), task.upToSequence(), exception);
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${agent.chat.persistence.summary-republish-interval-ms:60000}")
    public void republishPending() {
        if (!persistenceProperties.isSummaryEnabled()) {
            return;
        }
        repository.pendingSummaryTasks(1000).forEach(task -> {
            if (!publish(task)) {
                log.info("chat_summary_republish_deferred sessionId={} upToSequence={}",
                        task.sessionId(), task.upToSequence());
            }
        });
    }

    private boolean redisAvailable() {
        return redisProperties.isEnabled() && redisTemplate != null;
    }
}
