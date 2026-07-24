package com.example.agentplatform.util.rag.redis;

import com.example.agentplatform.service.rag.IngestJobQueue;
import com.example.agentplatform.service.rag.IngestQueueMessage;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public class RedisIngestJobQueue implements IngestJobQueue {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisIngestJobQueue.class);
    private final StringRedisTemplate redis;
    private final String stream;
    private final String group;
    private volatile boolean groupReady;

    public RedisIngestJobQueue(ObjectProvider<StringRedisTemplate> redisProvider,
                               String stream,
                               String group) {
        this.redis = redisProvider.getIfAvailable();
        this.stream = stream == null || stream.isBlank() ? "rag:ingest:jobs" : stream;
        this.group = group == null || group.isBlank() ? "rag-ingestion-workers" : group;
    }

    @Override
    public boolean publish(String jobId) {
        if (redis == null || jobId == null || jobId.isBlank()) {
            return false;
        }
        try {
            RecordId id = redis.opsForStream().add(stream, Map.of("jobId", jobId));
            ensureGroup();
            return id != null;
        } catch (RuntimeException exception) {
            groupReady = false;
            LOGGER.warn("Failed to publish RAG ingest job {} to Redis Stream: {}", jobId, exception.getMessage());
            return false;
        }
    }

    @Override
    public void publishNonBlocking(String jobId) {
        CompletableFuture.runAsync(() -> publish(jobId));
    }

    @Override
    public List<IngestQueueMessage> read(String consumerName, int count, Duration block) {
        if (redis == null) {
            return List.of();
        }
        try {
            ensureGroup();
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                    Consumer.from(group, consumerName),
                    StreamReadOptions.empty().count(Math.max(1, count)).block(block),
                    StreamOffset.create(stream, ReadOffset.lastConsumed()));
            return messages(records);
        } catch (RuntimeException exception) {
            groupReady = false;
            LOGGER.debug("Failed to read RAG ingest jobs from Redis Stream: {}", exception.getMessage());
            return List.of();
        }
    }

    @Override
    public List<IngestQueueMessage> claimPending(String consumerName,
                                                 int count,
                                                 Duration minimumIdleTime) {
        if (redis == null) {
            return List.of();
        }
        try {
            ensureGroup();
            PendingMessages pending = redis.opsForStream()
                    .pending(stream, group, Range.unbounded(), Math.max(1, count));
            List<RecordId> ids = new ArrayList<>();
            for (PendingMessage message : pending) {
                if (message.getElapsedTimeSinceLastDelivery().compareTo(minimumIdleTime) >= 0) {
                    ids.add(message.getId());
                }
            }
            if (ids.isEmpty()) {
                return List.of();
            }
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().claim(
                    stream, group, consumerName, minimumIdleTime, ids.toArray(RecordId[]::new));
            return messages(records);
        } catch (RuntimeException exception) {
            groupReady = false;
            LOGGER.debug("Failed to reclaim pending RAG ingest jobs: {}", exception.getMessage());
            return List.of();
        }
    }

    @Override
    public void acknowledge(String recordId) {
        if (redis == null || recordId == null || recordId.isBlank()) {
            return;
        }
        try {
            redis.opsForStream().acknowledge(stream, group, recordId);
        } catch (RuntimeException ignored) {
            groupReady = false;
            LOGGER.debug("Failed to acknowledge RAG ingest Stream record {}", recordId);
            // Pending reclaim will retry acknowledgements lost during Redis outages.
        }
    }

    private synchronized void ensureGroup() {
        if (groupReady || redis == null) {
            return;
        }
        try {
            redis.opsForStream().createGroup(stream, ReadOffset.from("0-0"), group);
        } catch (RuntimeException exception) {
            if (!hasMessage(exception, "BUSYGROUP")) {
                throw exception;
            }
        }
        groupReady = true;
    }

    private boolean hasMessage(Throwable throwable, String fragment) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains(fragment)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private List<IngestQueueMessage> messages(List<MapRecord<String, Object, Object>> records) {
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream()
                .map(record -> new IngestQueueMessage(
                        record.getId().getValue(), String.valueOf(record.getValue().get("jobId"))))
                .filter(message -> !message.jobId().isBlank() && !"null".equals(message.jobId()))
                .toList();
    }
}
