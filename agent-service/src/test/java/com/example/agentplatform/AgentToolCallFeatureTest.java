package com.example.agentplatform;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Iterator;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

class AgentToolCallFeatureTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void executePersistsRunAndToolStepThenQueryByRunId() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            AgentController controller = controller(repository, request -> Mono.just(jsonResponse(Map.of(
                    "run_id", "run-1",
                    "user_id", "u-1",
                    "session_id", "s-1",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "COMPLETED",
                    "final_answer", "计算结果是 96。",
                    "tool_calls", List.of(Map.of(
                            "tool_call_id", "call-1",
                            "tool_name", "calculator",
                            "arguments", Map.of("expression", "12 * 8"),
                            "result", Map.of("result", 96),
                            "status", "SUCCESS",
                            "duration_ms", 12
                    ))
            ))));

            controller.execute(new AgentRunRequest("计算 12 * 8", "plan_execute", Map.of(), "u-1", "s-1", "run-1", null)).block();

            AgentRunHistory history = controller.run("run-1").data();
            assertEquals("run-1", history.run().runId());
            assertEquals("u-1", history.run().userId());
            assertEquals("s-1", history.run().sessionId());
            assertEquals("COMPLETED", history.run().status());
            assertEquals(1, history.steps().size());
            assertEquals("calculator", history.steps().get(0).toolName());
            assertEquals("SUCCESS", history.steps().get(0).status());
        });
    }

    @Test
    void listRunsBySessionAndUser() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            repository.saveRunFromResponse(Map.of(
                    "run_id", "run-2",
                    "user_id", "u-2",
                    "session_id", "s-2",
                    "mode", "plan_execute",
                    "provider", "qwen",
                    "model", "qwen-plus",
                    "status", "COMPLETED",
                    "final_answer", "done",
                    "tool_calls", List.of()
            ), "input");

            AgentController controller = controller(repository, request -> Mono.just(jsonResponse(Map.of())));

            assertEquals("run-2", controller.sessionRuns("s-2").data().get(0).runId());
            assertEquals("run-2", controller.userRuns("u-2").data().get(0).runId());
        });
    }

    @Test
    void cancelUpdatesRunStatus() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            repository.saveRunFromResponse(Map.of(
                    "run_id", "run-3",
                    "user_id", "u-3",
                    "session_id", "s-3",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "RUNNING",
                    "final_answer", "",
                    "tool_calls", List.of()
            ), "input");
            AgentController controller = controller(repository, request -> Mono.just(jsonResponse(Map.of("cancelled", true))));

            controller.cancel("run-3").block();

            assertEquals("CANCELLED", controller.run("run-3").data().run().status());
        });
    }

    private ApplicationContextRunner newContext() {
        return new ApplicationContextRunner()
                .withUserConfiguration(AgentApplication.class)
                .withPropertyValues(
                        "spring.datasource.url=jdbc:h2:mem:agent_tool_call;MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "spring.datasource.username=sa",
                        "spring.datasource.password=",
                        "spring.datasource.driver-class-name=org.h2.Driver"
                );
    }

    private AgentController controller(AgentToolCallRepository repository, ExchangeFunction exchange) {
        ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redis = new EmptyObjectProvider<>();
        return new AgentController("http://python-agent.test", WebClient.builder().exchangeFunction(exchange), repository, redis);
    }

    private ClientResponse jsonResponse(Map<String, Object> body) {
        try {
            return ClientResponse.create(HttpStatus.OK)
                    .header("Content-Type", "application/json")
                    .body(objectMapper.writeValueAsString(body))
                    .build();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static final class EmptyObjectProvider<T> implements ObjectProvider<T> {
        @Override
        public Iterator<T> iterator() {
            return List.<T>of().iterator();
        }

        @Override
        public T getObject(Object... args) {
            return null;
        }

        @Override
        public T getIfAvailable() {
            return null;
        }

        @Override
        public T getIfUnique() {
            return null;
        }

        @Override
        public T getObject() {
            return null;
        }
    }
}
