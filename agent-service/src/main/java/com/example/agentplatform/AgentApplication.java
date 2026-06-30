package com.example.agentplatform;

import com.example.agentplatform.common.web.ApiResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@SpringBootApplication(scanBasePackages = "com.example.agentplatform")
public class AgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentApplication.class, args);
    }
}

@RestController
@RequestMapping("/api/agents")
class AgentController {
    private static final String DEFAULT_USER = "demo-user";
    private static final String DEFAULT_SESSION = "frontend-demo";

    private final WebClient webClient;
    private final AgentToolCallRepository repository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConcurrentMap<String, List<AgentStreamEvent>> fallbackReplay = new ConcurrentHashMap<>();

    AgentController(@Value("${python.agent.base-url:http://localhost:8100}") String pythonAgentBaseUrl,
                    WebClient.Builder builder,
                    AgentToolCallRepository repository,
                    ObjectProvider<StringRedisTemplate> redisTemplate) {
        this.webClient = builder.baseUrl(pythonAgentBaseUrl).build();
        this.repository = repository;
        this.redisTemplate = redisTemplate.getIfAvailable();
    }

    @PostMapping("/execute")
    Mono<ApiResponse<Map<String, Object>>> execute(@RequestBody AgentRunRequest request) {
        AgentRunRequest normalized = normalize(request);
        return webClient.post()
                .uri("/agent/execute")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(normalized)
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .map(response -> {
                    repository.saveRunFromResponse(response, normalized.input());
                    return ApiResponse.success(response);
                });
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<Map<String, Object>>> stream(@RequestBody AgentRunRequest request) {
        AgentRunRequest normalized = normalize(request);
        if (normalized.lastEventId() != null && normalized.lastEventId() > 0) {
            return Flux.fromIterable(replay(normalized.runId(), normalized.lastEventId()))
                    .map(event -> ServerSentEvent.<Map<String, Object>>builder(event.data())
                            .id(Long.toString(event.id()))
                            .event(event.type())
                            .build());
        }
        return webClient.post()
                .uri("/agent/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(normalized)
                .retrieve()
                .bodyToFlux(String.class)
                .flatMapIterable(this::parseSseChunk)
                .map(event -> {
                    persistStreamEvent(normalized, event);
                    appendReplay(normalized.runId(), event);
                    return ServerSentEvent.<Map<String, Object>>builder(event.data())
                            .id(Long.toString(event.id()))
                            .event(event.type())
                            .build();
                });
    }

    @GetMapping("/tools")
    Mono<ApiResponse<Map<String, Object>>> tools() {
        return webClient.get()
                .uri("/tools")
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .map(ApiResponse::success);
    }

    @GetMapping("/runs/{runId}")
    ApiResponse<AgentRunHistory> run(@PathVariable String runId) {
        return ApiResponse.success(repository.history(runId));
    }

    @GetMapping("/sessions/{sessionId}/runs")
    ApiResponse<List<AgentToolCallRun>> sessionRuns(@PathVariable String sessionId) {
        return ApiResponse.success(repository.listBySession(sessionId));
    }

    @GetMapping("/users/{userId}/runs")
    ApiResponse<List<AgentToolCallRun>> userRuns(@PathVariable String userId) {
        return ApiResponse.success(repository.listByUser(userId));
    }

    @PostMapping("/stream/{runId}/cancel")
    Mono<ApiResponse<Map<String, Object>>> cancel(@PathVariable String runId) {
        writeCancel(runId);
        repository.updateStatus(runId, "CANCELLED");
        return webClient.post()
                .uri("/agent/stream/{runId}/cancel", runId)
                .retrieve()
                .bodyToMono(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {})
                .onErrorReturn(Map.of("cancelled", true))
                .map(ApiResponse::success);
    }

    private AgentRunRequest normalize(AgentRunRequest request) {
        String runId = request.runId() == null || request.runId().isBlank() ? UUID.randomUUID().toString() : request.runId();
        String userId = request.userId() == null || request.userId().isBlank() ? DEFAULT_USER : request.userId();
        String sessionId = request.sessionId() == null || request.sessionId().isBlank() ? DEFAULT_SESSION : request.sessionId();
        String mode = request.mode() == null || request.mode().isBlank() ? "plan_execute" : request.mode();
        Map<String, Object> context = request.context() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(request.context());
        context.putIfAbsent("userId", userId);
        context.putIfAbsent("sessionId", sessionId);
        return new AgentRunRequest(request.input(), mode, context, userId, sessionId, runId, request.lastEventId());
    }

    private void persistStreamEvent(AgentRunRequest request, AgentStreamEvent event) {
        Map<String, Object> data = event.data();
        if ("meta".equals(event.type())) {
            repository.saveRunFromResponse(Map.of(
                    "run_id", string(data.get("run_id"), request.runId()),
                    "user_id", string(data.get("user_id"), request.userId()),
                    "session_id", string(data.get("session_id"), request.sessionId()),
                    "mode", request.mode(),
                    "provider", string(data.get("provider"), ""),
                    "model", string(data.get("model"), ""),
                    "status", "RUNNING",
                    "final_answer", "",
                    "tool_calls", List.of()
            ), request.input());
            return;
        }
        if ("tool_call_end".equals(event.type()) || "tool_error".equals(event.type())) {
            Object rawStep = data.get("tool_call");
            if (rawStep instanceof Map<?, ?> step) {
                repository.saveStep(request.runId(), castMap(step));
            }
            return;
        }
        if ("final_answer".equals(event.type())) {
            repository.updateFinalAnswer(request.runId(), string(data.get("content"), ""));
            return;
        }
        if ("done".equals(event.type())) {
            repository.updateStatus(request.runId(), string(data.get("status"), "COMPLETED"));
        }
    }

    private List<AgentStreamEvent> parseSseChunk(String chunk) {
        if (chunk == null || chunk.isBlank()) {
            return List.of();
        }
        List<AgentStreamEvent> events = new ArrayList<>();
        for (String block : chunk.split("\\R\\R")) {
            if (block.isBlank()) {
                continue;
            }
            long id = 0;
            String type = "message";
            String dataJson = "{}";
            for (String line : block.lines().toList()) {
                if (line.startsWith("id:")) {
                    id = Long.parseLong(line.substring(3).trim());
                } else if (line.startsWith("event:")) {
                    type = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    dataJson = line.substring(5).trim();
                }
            }
            try {
                Map<String, Object> data = objectMapper.readValue(dataJson, new TypeReference<>() {});
                events.add(new AgentStreamEvent(id, type, data));
            } catch (Exception ignored) {
            }
        }
        return events;
    }

    private void appendReplay(String runId, AgentStreamEvent event) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        String value;
        try {
            value = objectMapper.writeValueAsString(Map.of("id", event.id(), "type", event.type(), "data", event.data()));
        } catch (Exception ignored) {
            return;
        }
        if (redisTemplate != null) {
            try {
                String key = replayKey(runId);
                redisTemplate.opsForList().rightPush(key, value);
                redisTemplate.expire(key, Duration.ofMinutes(30));
                return;
            } catch (Exception ignored) {
            }
        }
        fallbackReplay.computeIfAbsent(runId, ignored -> new ArrayList<>()).add(event);
    }

    private List<AgentStreamEvent> replay(String runId, long lastEventId) {
        if (redisTemplate != null) {
            try {
                List<String> values = redisTemplate.opsForList().range(replayKey(runId), 0, -1);
                if (values != null && !values.isEmpty()) {
                    return values.stream().map(this::replayEvent).filter(event -> event != null && event.id() > lastEventId).toList();
                }
            } catch (Exception ignored) {
            }
        }
        return fallbackReplay.getOrDefault(runId, List.of()).stream()
                .filter(event -> event.id() > lastEventId)
                .sorted(Comparator.comparingLong(AgentStreamEvent::id))
                .toList();
    }

    private AgentStreamEvent replayEvent(String json) {
        try {
            Map<String, Object> row = objectMapper.readValue(json, new TypeReference<>() {});
            return new AgentStreamEvent(((Number) row.get("id")).longValue(), string(row.get("type"), "message"), castMap(row.get("data")));
        } catch (Exception ignored) {
            return null;
        }
    }

    private void writeCancel(String runId) {
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(cancelKey(runId), "true", Duration.ofMinutes(30));
            } catch (Exception ignored) {
            }
        }
    }

    private String replayKey(String runId) {
        return "agent:dev:agent:run:" + runId + ":events";
    }

    private String cancelKey(String runId) {
        return "agent:dev:agent:run:" + runId + ":cancel";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, object) -> result.put(String.valueOf(key), object));
            return result;
        }
        return new LinkedHashMap<>();
    }

    private String string(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }
}

@Repository
class AgentToolCallRepository {
    private static final int MAX_TEXT = 2000;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    AgentToolCallRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    void init() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS agent_tool_call_run (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id VARCHAR(64) NOT NULL UNIQUE,
                    user_id VARCHAR(128) NOT NULL,
                    session_id VARCHAR(128) NOT NULL,
                    mode VARCHAR(32) NOT NULL,
                    provider VARCHAR(64),
                    model VARCHAR(128),
                    input_summary TEXT,
                    final_answer TEXT,
                    status VARCHAR(32) NOT NULL,
                    create_time DATETIME NOT NULL,
                    update_time DATETIME NOT NULL,
                    INDEX idx_agent_run_user(user_id, create_time),
                    INDEX idx_agent_run_session(session_id, create_time)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS agent_tool_call_step (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    run_id VARCHAR(64) NOT NULL,
                    tool_call_id VARCHAR(128),
                    tool_name VARCHAR(128) NOT NULL,
                    arguments_summary TEXT,
                    result_summary TEXT,
                    error_code VARCHAR(64),
                    error_message TEXT,
                    retryable BOOLEAN DEFAULT FALSE,
                    status VARCHAR(32) NOT NULL,
                    duration_ms BIGINT DEFAULT 0,
                    create_time DATETIME NOT NULL,
                    INDEX idx_agent_step_run(run_id, create_time)
                )
                """);
    }

    void saveRunFromResponse(Map<String, Object> response, String input) {
        String runId = string(response.get("run_id"), UUID.randomUUID().toString());
        String userId = string(response.get("user_id"), "demo-user");
        String sessionId = string(response.get("session_id"), "frontend-demo");
        Instant now = Instant.now();
        int updated = jdbcTemplate.update("""
                        UPDATE agent_tool_call_run
                        SET user_id = ?, session_id = ?, mode = ?, provider = ?, model = ?, input_summary = ?,
                            final_answer = ?, status = ?, update_time = ?
                        WHERE run_id = ?
                        """,
                userId, sessionId, string(response.get("mode"), "plan_execute"), string(response.get("provider"), ""),
                string(response.get("model"), ""), truncate(input), truncate(string(response.get("final_answer"), "")),
                string(response.get("status"), "COMPLETED"), now, runId);
        if (updated == 0) {
            jdbcTemplate.update("""
                            INSERT INTO agent_tool_call_run(run_id, user_id, session_id, mode, provider, model, input_summary, final_answer, status, create_time, update_time)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """,
                    runId, userId, sessionId, string(response.get("mode"), "plan_execute"), string(response.get("provider"), ""),
                    string(response.get("model"), ""), truncate(input), truncate(string(response.get("final_answer"), "")),
                    string(response.get("status"), "COMPLETED"), now, now);
        }
        Object toolCalls = response.get("tool_calls");
        if (toolCalls instanceof List<?> calls) {
            calls.stream()
                    .filter(Map.class::isInstance)
                    .map(this::castMap)
                    .forEach(step -> saveStep(runId, step));
        }
    }

    void saveStep(String runId, Map<String, Object> step) {
        Map<String, Object> error = castMap(step.get("error"));
        jdbcTemplate.update("""
                        INSERT INTO agent_tool_call_step(run_id, tool_call_id, tool_name, arguments_summary, result_summary,
                            error_code, error_message, retryable, status, duration_ms, create_time)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                runId,
                string(step.get("tool_call_id"), ""),
                string(step.get("tool_name"), ""),
                jsonSummary(step.get("arguments")),
                jsonSummary(step.get("result")),
                string(error.get("error_code"), ""),
                truncate(string(error.get("message"), "")),
                Boolean.TRUE.equals(error.get("retryable")),
                string(step.get("status"), error.isEmpty() ? "SUCCESS" : "FAILED"),
                number(step.get("duration_ms")),
                Instant.now());
    }

    AgentRunHistory history(String runId) {
        return new AgentRunHistory(findRun(runId), steps(runId));
    }

    List<AgentToolCallRun> listBySession(String sessionId) {
        return jdbcTemplate.query("SELECT * FROM agent_tool_call_run WHERE session_id = ? ORDER BY create_time DESC, id DESC",
                (rs, rowNum) -> run(rs), sessionId);
    }

    List<AgentToolCallRun> listByUser(String userId) {
        return jdbcTemplate.query("SELECT * FROM agent_tool_call_run WHERE user_id = ? ORDER BY create_time DESC, id DESC",
                (rs, rowNum) -> run(rs), userId);
    }

    void updateFinalAnswer(String runId, String finalAnswer) {
        jdbcTemplate.update("UPDATE agent_tool_call_run SET final_answer = ?, update_time = ? WHERE run_id = ?",
                truncate(finalAnswer), Instant.now(), runId);
    }

    void updateStatus(String runId, String status) {
        jdbcTemplate.update("UPDATE agent_tool_call_run SET status = ?, update_time = ? WHERE run_id = ?",
                status, Instant.now(), runId);
    }

    private AgentToolCallRun findRun(String runId) {
        try {
            return jdbcTemplate.queryForObject("SELECT * FROM agent_tool_call_run WHERE run_id = ?",
                    (rs, rowNum) -> run(rs), runId);
        } catch (EmptyResultDataAccessException exception) {
            throw new IllegalArgumentException("Agent run 不存在：" + runId);
        }
    }

    private List<AgentToolCallStep> steps(String runId) {
        return jdbcTemplate.query("SELECT * FROM agent_tool_call_step WHERE run_id = ? ORDER BY create_time ASC, id ASC",
                (rs, rowNum) -> new AgentToolCallStep(
                        rs.getString("tool_call_id"),
                        rs.getString("tool_name"),
                        rs.getString("arguments_summary"),
                        rs.getString("result_summary"),
                        rs.getString("error_code"),
                        rs.getString("error_message"),
                        rs.getBoolean("retryable"),
                        rs.getString("status"),
                        rs.getLong("duration_ms"),
                        rs.getTimestamp("create_time").toInstant()
                ), runId);
    }

    private AgentToolCallRun run(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AgentToolCallRun(
                rs.getString("run_id"),
                rs.getString("user_id"),
                rs.getString("session_id"),
                rs.getString("mode"),
                rs.getString("provider"),
                rs.getString("model"),
                rs.getString("final_answer"),
                rs.getString("status"),
                rs.getTimestamp("create_time").toInstant(),
                rs.getTimestamp("update_time").toInstant()
        );
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, object) -> result.put(String.valueOf(key), object));
            return result;
        }
        return Map.of();
    }

    private String jsonSummary(Object value) {
        try {
            return truncate(objectMapper.writeValueAsString(value == null ? Map.of() : value));
        } catch (Exception exception) {
            return truncate(String.valueOf(value));
        }
    }

    private String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value;
    }

    private String string(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0;
    }
}

record AgentRunRequest(String input, String mode, Map<String, Object> context, String userId, String sessionId, String runId, Long lastEventId) {
}

record AgentStreamEvent(long id, String type, Map<String, Object> data) {
}

record AgentRunHistory(AgentToolCallRun run, List<AgentToolCallStep> steps) {
}

record AgentToolCallRun(String runId, String userId, String sessionId, String mode, String provider, String model,
                        String finalAnswer, String status, Instant createTime, Instant updateTime) {
}

record AgentToolCallStep(String toolCallId, String toolName, String argumentsSummary, String resultSummary,
                         String errorCode, String errorMessage, boolean retryable, String status, long durationMs,
                         Instant createTime) {
}
