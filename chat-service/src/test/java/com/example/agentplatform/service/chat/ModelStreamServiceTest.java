package com.example.agentplatform.service.chat;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ModelStreamServiceTest {
    private static final DefaultDataBufferFactory BUFFERS = new DefaultDataBufferFactory();

    @Test
    void parsesOpenAiCompatibleDeltaContentAsTokenEvents() {
        ModelStreamService service = new ModelStreamService(builder(stream("""
                data: {"choices":[{"delta":{"content":"你"}}]}

                data: {"choices":[{"delta":{"content":"好"}}]}

                data: [DONE]

                """)), config());

        StepVerifier.create(service.stream("deepseek", "prompt", "s-1"))
                .expectNextMatches(event -> event.id() == 1 && event.type() == ChatStreamEventType.META && "deepseek".equals(event.data().get("provider")))
                .expectNextMatches(event -> event.id() == 2 && event.type() == ChatStreamEventType.TOKEN && "你".equals(event.data().get("content")))
                .expectNextMatches(event -> event.id() == 3 && event.type() == ChatStreamEventType.TOKEN && "好".equals(event.data().get("content")))
                .expectNextMatches(event -> event.id() == 4 && event.type() == ChatStreamEventType.METRICS)
                .expectNextMatches(event -> event.id() == 5 && event.type() == ChatStreamEventType.DONE)
                .verifyComplete();
    }

    @Test
    void fallsBackToQwenWhenDeepSeekStreamFails() {
        AtomicInteger calls = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                return Mono.just(ClientResponse.create(HttpStatus.BAD_GATEWAY).body("down").build());
            }
            return Mono.just(stream("""
                    data: {"choices":[{"delta":{"content":"兜底"}}]}

                    data: [DONE]

                    """));
        };

        ModelStreamService service = new ModelStreamService(WebClient.builder().exchangeFunction(exchange), config());

        StepVerifier.create(service.stream("deepseek", "prompt", "s-2"))
                .expectNextMatches(event -> event.type() == ChatStreamEventType.META && "qwen".equals(event.data().get("provider")))
                .expectNextMatches(event -> event.type() == ChatStreamEventType.TOKEN && "兜底".equals(event.data().get("content")))
                .expectNextMatches(event -> event.type() == ChatStreamEventType.METRICS)
                .expectNextMatches(event -> event.type() == ChatStreamEventType.DONE)
                .verifyComplete();
        assertEquals(2, calls.get());
    }

    @Test
    void recordsTtftOnFirstTokenMetrics() {
        ModelStreamService service = new ModelStreamService(builder(stream("""
                data: {"choices":[{"delta":{"content":"首"}}]}

                data: [DONE]

                """)), config());

        List<ChatStreamEvent> events = service.stream("deepseek", "prompt", "s-3").collectList().block(Duration.ofSeconds(3));

        ChatStreamEvent metrics = events.stream()
                .filter(event -> event.type() == ChatStreamEventType.METRICS)
                .findFirst()
                .orElseThrow();
        assertTrue(((Number) metrics.data().get("ttftMs")).longValue() >= 0);
    }

    @Test
    void cancelStopsDownstreamStreamAndEmitsDone() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ExchangeFunction exchange = request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "text/event-stream")
                .body(Flux.<DataBuffer>never().doOnCancel(() -> cancelled.set(true)))
                .build());
        ModelStreamService service = new ModelStreamService(WebClient.builder().exchangeFunction(exchange), config());

        Flux<ChatStreamEvent> stream = service.stream("deepseek", "prompt", "s-4");

        StepVerifier.create(stream)
                .expectNextMatches(event -> event.type() == ChatStreamEventType.META)
                .then(() -> service.cancel("s-4"))
                .expectNextMatches(event -> event.type() == ChatStreamEventType.METRICS)
                .expectNextMatches(event -> event.type() == ChatStreamEventType.DONE)
                .verifyComplete();
        assertTrue(cancelled.get());
    }

    @Test
    void replaysEventsAfterLastEventIdAndErrorsWhenBufferMissing() {
        ChatStreamReplayBuffer buffer = new ChatStreamReplayBuffer(Duration.ofMinutes(1), 16);
        buffer.append("s-5", new ChatStreamEvent(1, ChatStreamEventType.META, Map.of("provider", "deepseek")));
        buffer.append("s-5", new ChatStreamEvent(2, ChatStreamEventType.TOKEN, Map.of("content", "A")));
        buffer.append("s-5", new ChatStreamEvent(3, ChatStreamEventType.DONE, Map.of()));

        assertEquals(List.of(2L, 3L), buffer.replay("s-5", 1).stream().map(ChatStreamEvent::id).toList());
        ChatStreamEvent missing = buffer.replayOrError("missing", 1).get(0);
        assertEquals(ChatStreamEventType.ERROR, missing.type());
        assertTrue(String.valueOf(missing.data().get("message")).contains("replay buffer"));
    }

    private WebClient.Builder builder(ClientResponse response) {
        return WebClient.builder().exchangeFunction(request -> Mono.just(response));
    }

    private ClientResponse stream(String body) {
        return ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "text/event-stream")
                .body(body)
                .build();
    }

    private ModelStreamProperties config() {
        return new ModelStreamProperties(
                new ModelStreamProperties.Provider("deepseek", "https://deepseek.test/v1", "test-key", "deepseek-chat"),
                new ModelStreamProperties.Provider("qwen", "https://qwen.test/v1", "test-key", "qwen-plus"),
                Duration.ofSeconds(30)
        );
    }
}
