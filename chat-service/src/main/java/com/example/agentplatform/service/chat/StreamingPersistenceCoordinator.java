package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.domain.chat.ChatMessage;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Component
public class StreamingPersistenceCoordinator {
    private static final Logger log = LoggerFactory.getLogger(StreamingPersistenceCoordinator.class);
    private static final Duration DEFAULT_FLUSH_INTERVAL = Duration.ofMillis(250);
    private static final int DEFAULT_FLUSH_BYTES = 1024;

    private final ChatPersistenceRepository repository;
    private final ScheduledExecutorService scheduler;
    private final Duration flushInterval;
    private final int flushBytes;
    private final boolean ownsScheduler;
    private final Map<String, PersistenceState> states = new ConcurrentHashMap<>();

    @Autowired
    public StreamingPersistenceCoordinator(ChatPersistenceRepository repository) {
        this(repository, Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "chat-stream-persistence");
            thread.setDaemon(true);
            return thread;
        }), DEFAULT_FLUSH_INTERVAL, DEFAULT_FLUSH_BYTES, true);
    }

    StreamingPersistenceCoordinator(ChatPersistenceRepository repository, ScheduledExecutorService scheduler,
                                    Duration flushInterval, int flushBytes) {
        this(repository, scheduler, flushInterval, flushBytes, false);
    }

    private StreamingPersistenceCoordinator(ChatPersistenceRepository repository, ScheduledExecutorService scheduler,
                                            Duration flushInterval, int flushBytes, boolean ownsScheduler) {
        this.repository = repository;
        this.scheduler = scheduler;
        this.flushInterval = flushInterval;
        this.flushBytes = flushBytes;
        this.ownsScheduler = ownsScheduler;
    }

    public void register(ChatMessage generatingMessage) {
        if (generatingMessage == null || !"GENERATING".equals(generatingMessage.status())) {
            throw new IllegalArgumentException("a GENERATING assistant message is required");
        }
        PersistenceState previous = states.putIfAbsent(generatingMessage.id(),
                new PersistenceState(generatingMessage.content(), generatingMessage.contentRevision()));
        if (previous != null) {
            throw new IllegalStateException("stream persistence already registered: " + generatingMessage.id());
        }
    }

    public void onSnapshot(String messageId, String fullContent) {
        PersistenceState state = requiredState(messageId);
        synchronized (state) {
            state.latestContent = safeContent(fullContent);
            if (byteSize(state.latestContent) - byteSize(state.persistedContent) >= flushBytes) {
                flushOrReschedule(messageId, state);
            } else {
                schedule(messageId, state);
            }
        }
    }

    public void complete(String messageId, String fullContent, String status, Map<String, Object> metadata) {
        PersistenceState state = requiredState(messageId);
        synchronized (state) {
            cancelScheduled(state);
            state.latestContent = safeContent(fullContent);
            state.revision = repository.finishGenerating(messageId, state.revision, state.latestContent,
                    estimateTokens(state.latestContent), status, metadata);
            state.persistedContent = state.latestContent;
        }
        states.remove(messageId, state);
    }

    private void flushOrReschedule(String messageId, PersistenceState state) {
        try {
            flush(state, messageId);
        } catch (RuntimeException exception) {
            log.warn("chat_stream_flush_failed messageId={} revision={}", messageId, state.revision, exception);
            schedule(messageId, state);
        }
    }

    private void flush(PersistenceState state, String messageId) {
        if (state.latestContent.equals(state.persistedContent)) {
            return;
        }
        state.revision = repository.updateGeneratingSnapshot(messageId, state.revision, state.latestContent,
                estimateTokens(state.latestContent));
        state.persistedContent = state.latestContent;
    }

    private void schedule(String messageId, PersistenceState state) {
        if (state.scheduled != null && !state.scheduled.isDone()) {
            return;
        }
        state.scheduled = scheduler.schedule(() -> {
            synchronized (state) {
                state.scheduled = null;
                if (states.get(messageId) == state) {
                    flushOrReschedule(messageId, state);
                }
            }
        }, flushInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void cancelScheduled(PersistenceState state) {
        if (state.scheduled != null) {
            state.scheduled.cancel(false);
            state.scheduled = null;
        }
    }

    private PersistenceState requiredState(String messageId) {
        PersistenceState state = states.get(messageId);
        if (state == null) {
            throw new IllegalStateException("stream persistence is not registered: " + messageId);
        }
        return state;
    }

    private int byteSize(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private int estimateTokens(String text) {
        return text.isBlank() ? 0 : Math.max(1, text.length() / 2);
    }

    private String safeContent(String content) {
        return content == null ? "" : content;
    }

    @PreDestroy
    public void close() {
        if (ownsScheduler) {
            scheduler.shutdown();
        }
    }

    private static final class PersistenceState {
        private String latestContent;
        private String persistedContent;
        private long revision;
        private ScheduledFuture<?> scheduled;

        private PersistenceState(String content, long revision) {
            this.latestContent = content == null ? "" : content;
            this.persistedContent = this.latestContent;
            this.revision = revision;
        }
    }
}
