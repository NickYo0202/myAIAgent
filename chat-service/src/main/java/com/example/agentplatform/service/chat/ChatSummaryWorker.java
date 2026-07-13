package com.example.agentplatform.service.chat;

import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.domain.chat.ChatSummaryTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class ChatSummaryWorker {
    private static final Logger log = LoggerFactory.getLogger(ChatSummaryWorker.class);
    private static final String GROUP = "chat-summary-workers";
    private final StringRedisTemplate redisTemplate;
    private final ChatSummaryProcessor processor;
    private final ChatPersistenceProperties persistenceProperties;
    private final AgentRedisProperties redisProperties;
    private final AgentRedisKeys keys;
    private final String consumerName;
    private volatile boolean groupReady;

    public ChatSummaryWorker(ObjectProvider<StringRedisTemplate> redisTemplate,
                             ChatSummaryProcessor processor,
                             ChatPersistenceProperties persistenceProperties,
                             AgentRedisProperties redisProperties) {
        this.redisTemplate = redisTemplate.getIfAvailable();
        this.processor = processor;
        this.persistenceProperties = persistenceProperties;
        this.redisProperties = redisProperties;
        this.keys = new AgentRedisKeys(redisProperties.getEnv());
        this.consumerName = ManagementFactory.getRuntimeMXBean().getName().replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    @Scheduled(fixedDelayString = "${agent.chat.persistence.summary-poll-interval-ms:1000}")
    public void poll() {
        if (!persistenceProperties.isSummaryEnabled() || !redisProperties.isEnabled() || redisTemplate == null) {
            return;
        }
        try {
            ensureGroup();
            process(reclaimPending());
            List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                    Consumer.from(GROUP, consumerName),
                    StreamReadOptions.empty().count(10),
                    StreamOffset.create(keys.chatSummaryTasks(), ReadOffset.lastConsumed()));
            process(records);
        } catch (Exception exception) {
            groupReady = false;
            log.warn("chat_summary_worker_poll_failed consumer={}", consumerName, exception);
        }
    }

    private void ensureGroup() {
        if (groupReady) {
            return;
        }
        String stream = keys.chatSummaryTasks();
        try {
            redisTemplate.opsForStream().createGroup(stream, ReadOffset.from("0-0"), GROUP);
        } catch (Exception exception) {
            if (containsMessage(exception, "requires the key to exist")) {
                redisTemplate.opsForStream().add(stream, Map.of("type", "bootstrap"));
                try {
                    redisTemplate.opsForStream().createGroup(stream, ReadOffset.from("0-0"), GROUP);
                } catch (Exception createException) {
                    if (!containsMessage(createException, "BUSYGROUP")) {
                        throw createException;
                    }
                }
            } else if (!containsMessage(exception, "BUSYGROUP")) {
                throw exception;
            }
        }
        groupReady = true;
    }

    private List<MapRecord<String, Object, Object>> reclaimPending() {
        String stream = keys.chatSummaryTasks();
        PendingMessages pending = redisTemplate.opsForStream().pending(stream, GROUP, Range.unbounded(), 20);
        List<RecordId> stale = new ArrayList<>();
        Duration pendingIdle = Duration.ofMillis(persistenceProperties.getSummaryPendingIdleMs());
        for (PendingMessage message : pending) {
            if (message.getElapsedTimeSinceLastDelivery().compareTo(pendingIdle) >= 0) {
                stale.add(message.getId());
            }
        }
        if (stale.isEmpty()) {
            return List.of();
        }
        return redisTemplate.opsForStream().claim(stream, GROUP, consumerName, pendingIdle,
                stale.toArray(RecordId[]::new));
    }

    private void process(List<MapRecord<String, Object, Object>> records) {
        if (records == null) {
            return;
        }
        for (MapRecord<String, Object, Object> record : records) {
            try {
                ChatSummaryTask task = task(record.getValue());
                if (task == null || processor.process(task)) {
                    redisTemplate.opsForStream().acknowledge(keys.chatSummaryTasks(), GROUP, record.getId());
                }
            } catch (Exception exception) {
                log.warn("chat_summary_task_failed recordId={}", record.getId(), exception);
            }
        }
    }

    private ChatSummaryTask task(Map<Object, Object> value) {
        Object sessionId = value.get("sessionId");
        Object upToSequence = value.get("upToSequence");
        if (sessionId == null || upToSequence == null) {
            return null;
        }
        return new ChatSummaryTask(String.valueOf(sessionId), Long.parseLong(String.valueOf(upToSequence)));
    }

    private boolean containsMessage(Throwable throwable, String expected) {
        Throwable current = throwable;
        while (current != null) {
            if (String.valueOf(current.getMessage()).contains(expected)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
