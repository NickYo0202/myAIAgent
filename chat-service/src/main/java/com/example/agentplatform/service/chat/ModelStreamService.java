package com.example.agentplatform.service.chat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

@Service
public class ModelStreamService {
    private final WebClient webClient;
    private final ModelStreamProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConcurrentMap<String, Sinks.Empty<Void>> cancellations = new ConcurrentHashMap<>();

    public ModelStreamService() {
        this(WebClient.builder(), ModelStreamProperties.fromEnvironment());
    }

    ModelStreamService(WebClient.Builder builder, ModelStreamProperties properties) {
        this.webClient = builder.build();
        this.properties = properties;
    }

    public Flux<ChatStreamEvent> stream(String model, String prompt, String streamId) {
        String id = streamId == null || streamId.isBlank() ? "stream-" + System.nanoTime() : streamId;
        AtomicLong eventId = new AtomicLong();
        Instant startedAt = Instant.now();
        AtomicReference<Instant> firstTokenAt = new AtomicReference<>();
        AtomicBoolean emittedToken = new AtomicBoolean(false);
        AtomicBoolean providerAccepted = new AtomicBoolean(false);
        AtomicLong tokenCount = new AtomicLong();
        Sinks.Empty<Void> cancelSignal = Sinks.empty();
        cancellations.put(id, cancelSignal);

        return providerStream(selectPrimary(model), prompt, eventId, startedAt, firstTokenAt, emittedToken, tokenCount, providerAccepted)
                .onErrorResume(error -> providerAccepted.get()
                        ? Flux.error(error)
                        : providerStream(properties.qwen(), prompt, eventId, startedAt, firstTokenAt, emittedToken, tokenCount, providerAccepted))
                .takeUntilOther(cancelSignal.asMono())
                .concatWith(Mono.fromSupplier(() -> metricsEvent(eventId, startedAt, firstTokenAt, tokenCount)))
                .concatWith(Mono.fromSupplier(() -> doneEvent(eventId)))
                .doFinally(signalType -> cancellations.remove(id));
    }

    public void cancel(String streamId) {
        Sinks.Empty<Void> signal = cancellations.get(streamId);
        if (signal != null) {
            signal.tryEmitEmpty();
        }
    }

    private Flux<ChatStreamEvent> providerStream(ModelStreamProperties.Provider provider, String prompt, AtomicLong eventId,
                                                 Instant startedAt, AtomicReference<Instant> firstTokenAt, AtomicBoolean emittedToken,
                                                 AtomicLong tokenCount, AtomicBoolean providerAccepted) {
        if (provider == null || !provider.enabled()) {
            return Flux.error(new IllegalStateException("provider disabled: " + (provider == null ? "unknown" : provider.name())));
        }
        return callProvider(provider, prompt, eventId, startedAt, firstTokenAt, emittedToken, tokenCount, providerAccepted)
                .timeout(properties.requestTimeout());
    }

    private Flux<ChatStreamEvent> callProvider(ModelStreamProperties.Provider provider, String prompt, AtomicLong eventId,
                                               Instant startedAt, AtomicReference<Instant> firstTokenAt, AtomicBoolean emittedToken,
                                               AtomicLong tokenCount, AtomicBoolean providerAccepted) {
        Map<String, Object> body = Map.of(
                "model", provider.model(),
                "stream", true,
                "messages", List.of(
                        Map.of("role", "system", "content", "你是企业级 AI Agent 平台中的中文助手。回答必须基于给定上下文；若无依据，只回答“不知道”。"),
                        Map.of("role", "user", "content", prompt == null ? "" : prompt)
                )
        );
        return webClient.post()
                .uri(provider.endpoint())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .header("Authorization", "Bearer " + provider.apiKey())
                .bodyValue(body)
                .exchangeToFlux(response -> {
                    if (response.statusCode().is2xxSuccessful()) {
                        providerAccepted.set(true);
                        return Flux.concat(
                                Mono.just(metaEvent(eventId, provider)),
                                response.bodyToFlux(String.class)
                                        .flatMapIterable(this::splitLines)
                                        .filter(line -> !line.isBlank())
                                        .flatMap(line -> parseContent(line, provider.name()))
                                        .filter(content -> !content.isBlank())
                                        .map(content -> {
                                            Instant now = Instant.now();
                                            boolean first = emittedToken.compareAndSet(false, true);
                                            if (first) {
                                                firstTokenAt.compareAndSet(null, now);
                                            }
                                            tokenCount.incrementAndGet();
                                            return tokenEvent(eventId, content);
                                        })
                        );
                    }
                    return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .flatMapMany(text -> Flux.error(new IllegalStateException(provider.name() + " stream failed: " + response.statusCode())));
                });
    }

    private List<String> splitLines(String chunk) {
        return chunk == null ? List.of() : chunk.lines().map(String::trim).filter(line -> !line.isBlank()).toList();
    }

    private Flux<String> parseContent(String line, String provider) {
        String payload = line.startsWith("data:") ? line.substring("data:".length()).trim() : line.trim();
        if (payload.isBlank() || "[DONE]".equals(payload)) {
            return Flux.empty();
        }
        try {
            Map<String, Object> json = objectMapper.readValue(payload, new TypeReference<>() {});
            Object choices = json.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
                Object delta = first.get("delta");
                if (delta instanceof Map<?, ?> deltaMap) {
                    Object content = deltaMap.get("content");
                    if (content instanceof String text) {
                        return Flux.just(text);
                    }
                }
            }
        } catch (Exception exception) {
            return Flux.error(new IllegalStateException(provider + " stream parse failed", exception));
        }
        return Flux.empty();
    }

    private ModelStreamProperties.Provider selectPrimary(String model) {
        if ("qwen".equalsIgnoreCase(model)) {
            return properties.qwen();
        }
        return properties.deepSeek();
    }

    private ChatStreamEvent metaEvent(AtomicLong eventId, ModelStreamProperties.Provider provider) {
        return new ChatStreamEvent(eventId.incrementAndGet(), ChatStreamEventType.META, Map.of(
                "provider", provider.name(),
                "model", provider.model()
        ));
    }

    private ChatStreamEvent tokenEvent(AtomicLong eventId, String content) {
        return new ChatStreamEvent(eventId.incrementAndGet(), ChatStreamEventType.TOKEN, Map.of("content", content));
    }

    private ChatStreamEvent metricsEvent(AtomicLong eventId, Instant startedAt, AtomicReference<Instant> firstTokenAt, AtomicLong tokenCount) {
        long elapsedMs = Duration.between(startedAt, Instant.now()).toMillis();
        Long ttftMs = Objects.isNull(firstTokenAt.get()) ? null : Duration.between(startedAt, firstTokenAt.get()).toMillis();
        Map<String, Object> metrics = ttftMs == null
                ? Map.of("elapsedMs", elapsedMs, "tokenCount", tokenCount.get())
                : Map.of("elapsedMs", elapsedMs, "ttftMs", ttftMs, "tokenCount", tokenCount.get());
        return new ChatStreamEvent(eventId.incrementAndGet(), ChatStreamEventType.METRICS, metrics);
    }

    private ChatStreamEvent doneEvent(AtomicLong eventId) {
        return new ChatStreamEvent(eventId.incrementAndGet(), ChatStreamEventType.DONE, Map.of());
    }
}
