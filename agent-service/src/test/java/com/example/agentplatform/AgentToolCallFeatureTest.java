package com.example.agentplatform;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Iterator;

import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.common.auth.JwtAuthProperties;
import com.example.agentplatform.common.auth.JwtTokenParser;
import com.example.agentplatform.common.auth.UserRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

class AgentToolCallFeatureTest {
    private static final String JWT_SECRET = "test-secret-1234567890-test-secret-1234567890";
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

            controller.execute(new AgentRunRequest("计算 12 * 8", "plan_execute", Map.of(), "u-forged", "s-1", "run-1", null), exchange("u-1")).block();

            AgentRunHistory history = controller.run("run-1", exchange("u-1")).data();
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

            assertEquals("run-2", controller.sessionRuns("s-2", exchange("u-2")).data().get(0).runId());
            assertEquals("run-2", controller.runs(exchange("u-2")).data().get(0).runId());
        });
    }

    @Test
    void executeIgnoresForgedUserIdAndSanitizesPythonResponse() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            AgentController controller = controller(repository, request -> Mono.just(jsonResponse(Map.of(
                    "run_id", "run-forged",
                    "user_id", "python-user",
                    "session_id", "python-session",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "COMPLETED",
                    "final_answer", "done",
                    "tool_calls", List.of()
            ))));

            Map<String, Object> response = controller.execute(
                    new AgentRunRequest("hello", "plan_execute", Map.of("userId", "context-forged"), "body-forged", "session-a", "run-forged", null),
                    exchange("jwt-user")
            ).block().data();

            assertEquals("jwt-user", response.get("user_id"));
            assertEquals("session-a", response.get("session_id"));
            AgentRunHistory history = controller.run("run-forged", exchange("jwt-user")).data();
            assertEquals("jwt-user", history.run().userId());
            assertEquals("session-a", history.run().sessionId());
        });
    }

    @Test
    void userCannotQueryOrCancelAnotherUsersRun() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            repository.saveRunFromResponse(Map.of(
                    "run_id", "run-other",
                    "user_id", "user-b",
                    "session_id", "session-b",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "RUNNING",
                    "final_answer", "",
                    "tool_calls", List.of()
            ), "input");
            AgentController controller = controller(repository, request -> Mono.just(jsonResponse(Map.of("cancelled", true))));

            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                    () -> controller.run("run-other", exchange("user-a"))).getStatusCode());
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                    () -> controller.cancel("run-other", exchange("user-a")).block()).getStatusCode());

            controller.cancel("run-other", adminExchange()).block();
            assertEquals("CANCELLED", controller.run("run-other", adminExchange()).data().run().status());
        });
    }

    @Test
    void userCannotReuseAnotherUsersRunIdForExecute() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            repository.saveRunFromResponse(Map.of(
                    "run_id", "run-owned",
                    "user_id", "user-b",
                    "session_id", "session-b",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "COMPLETED",
                    "final_answer", "done",
                    "tool_calls", List.of()
            ), "input");
            AgentController controller = controller(repository, request -> Mono.error(new AssertionError("python agent should not be called")));

            ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                    () -> controller.execute(new AgentRunRequest("takeover", "plan_execute", Map.of(), "forged", "session-a", "run-owned", null), exchange("user-a")).block());

            assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
            assertEquals("user-b", controller.run("run-owned", exchange("user-b")).data().run().userId());
        });
    }

    @Test
    void repositoryReserveRunKeepsOwnerAtomic() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);

            assertTrue(repository.reserveRun("run-reserved", "user-a", "session-a", "plan_execute", "input-a"));
            assertFalse(repository.reserveRun("run-reserved", "user-b", "session-b", "plan_execute", "input-b"));
            assertThrows(IllegalStateException.class, () -> repository.saveRunFromResponse(Map.of(
                    "run_id", "run-reserved",
                    "user_id", "user-b",
                    "session_id", "session-b",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "COMPLETED",
                    "final_answer", "takeover",
                    "tool_calls", List.of()
            ), "input-b"));

            AgentRunHistory history = controller(repository, request -> Mono.just(jsonResponse(Map.of())))
                    .run("run-reserved", exchange("user-a")).data();
            assertEquals("user-a", history.run().userId());
            assertEquals("session-a", history.run().sessionId());
            assertEquals("RUNNING", history.run().status());
        });
    }

    @Test
    void crossUserRunsRouteIsAdminOnlyAndOrdinaryPathIsUnavailable() {
        newContext().run(context -> {
            AgentToolCallRepository repository = context.getBean(AgentToolCallRepository.class);
            repository.saveRunFromResponse(Map.of(
                    "run_id", "run-user-path",
                    "user_id", "user-b",
                    "session_id", "session-b",
                    "mode", "plan_execute",
                    "provider", "deepseek",
                    "model", "deepseek-chat",
                    "status", "COMPLETED",
                    "final_answer", "done",
                    "tool_calls", List.of()
            ), "input");
            WebTestClient client = client(repository, request -> Mono.just(jsonResponse(Map.of())));

            client.get()
                    .uri("/api/agents/users/{userId}/runs", "user-b")
                    .header("Authorization", "Bearer " + userToken("user-a"))
                    .exchange()
                    .expectStatus().isNotFound();

            client.get()
                    .uri("/api/admin/agents/users/{userId}/runs", "user-b")
                    .header("Authorization", "Bearer " + userToken("user-a"))
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectBody()
                    .jsonPath("$.code").isEqualTo(-1);

            client.get()
                    .uri("/api/admin/agents/users/{userId}/runs", "user-b")
                    .header("Authorization", "Bearer " + adminToken())
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.code").isEqualTo(0)
                    .jsonPath("$.data[0].runId").isEqualTo("run-user-path");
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

            controller.cancel("run-3", exchange("u-3")).block();

            assertEquals("CANCELLED", controller.run("run-3", exchange("u-3")).data().run().status());
        });
    }

    private ApplicationContextRunner newContext() {
        return new ApplicationContextRunner()
                .withUserConfiguration(AgentApplication.class)
                .withPropertyValues(
                        "spring.datasource.url=jdbc:h2:mem:agent_tool_call;MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "spring.datasource.username=sa",
                        "spring.datasource.password=",
                        "spring.datasource.driver-class-name=org.h2.Driver",
                        "auth.jwt.secret=" + JWT_SECRET
                );
    }

    private AgentController controller(AgentToolCallRepository repository, ExchangeFunction exchange) {
        ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redis = new EmptyObjectProvider<>();
        return new AgentController("http://python-agent.test", WebClient.builder().exchangeFunction(exchange), repository, redis);
    }

    private WebTestClient client(AgentToolCallRepository repository, ExchangeFunction exchange) {
        JwtAuthProperties properties = new JwtAuthProperties();
        properties.setSecret(JWT_SECRET);
        return WebTestClient.bindToController(
                        controller(repository, exchange),
                        new AgentAdminController(repository)
                )
                .webFilter(new AgentAuthWebFilter(new JwtTokenParser(objectMapper, properties), objectMapper))
                .controllerAdvice(new AgentApiExceptionHandler())
                .configureClient()
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    private ServerWebExchange exchange(String userId) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/agents").build());
        AgentCurrentUserExchange.put(exchange, new CurrentUser(userId, userId, UserRole.USER));
        return exchange;
    }

    private ServerWebExchange adminExchange() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/admin/agents").build());
        AgentCurrentUserExchange.put(exchange, new CurrentUser("admin-1", "admin", UserRole.ADMIN));
        return exchange;
    }

    private String userToken(String userId) {
        return token(userId, userId, "USER");
    }

    private String adminToken() {
        return token("admin-1", "admin", "ADMIN");
    }

    private String token(String userId, String username, String role) {
        try {
            String header = objectMapper.writeValueAsString(Map.of("alg", "HS256", "typ", "JWT"));
            String payload = objectMapper.writeValueAsString(Map.of(
                    "sub", userId,
                    "username", username,
                    "role", role,
                    "jti", "jti-" + userId,
                    "iat", java.time.Instant.now().getEpochSecond(),
                    "exp", java.time.Instant.now().plusSeconds(600).getEpochSecond()
            ));
            String unsigned = base64Url(header) + "." + base64Url(payload);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(JWT_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            return unsigned + "." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(unsigned.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String base64Url(String value) {
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
