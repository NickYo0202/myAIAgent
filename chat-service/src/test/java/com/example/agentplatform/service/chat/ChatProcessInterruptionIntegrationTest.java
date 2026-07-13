package com.example.agentplatform.service.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "CHAT_PROCESS_IT", matches = "true")
class ChatProcessInterruptionIntegrationTest {
    private static final String JWT_SECRET = "process-test-secret-1234567890-process-test";
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void killedStreamKeepsPartialContentAndRestartRecoversStaleGeneratingMessage() throws Exception {
        String sessionId = "process-session-" + UUID.randomUUID();
        String streamId = "process-stream-" + UUID.randomUUID();
        Path childLog = Files.createTempFile("chat-process-acceptance", ".log");
        HttpServer stub = startStubServer();
        int appPort = freePort();
        Process child = null;
        try {
            child = startChatProcess(appPort, stub.getAddress().getPort(), childLog);
            awaitHttpServer(appPort, child, childLog);
            HttpResponse<java.io.InputStream> response = startStream(appPort, sessionId, streamId);
            assertEquals(200, response.statusCode());
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    response.body(), StandardCharsets.UTF_8))) {
                int tokenEvents = 0;
                String line;
                while (tokenEvents < 5 && (line = reader.readLine()) != null) {
                    if (line.contains("\"content\"")) {
                        tokenEvents++;
                    }
                }
                assertTrue(tokenEvents >= 5, "stream did not emit enough tokens before interruption");
                child.destroyForcibly();
                assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
                child = null;
            }

            PersistedAssistant interrupted = awaitAssistant(sessionId, "GENERATING", Duration.ofSeconds(5));
            assertFalse(interrupted.content().isBlank());
            backdateAssistant(interrupted.id());

            child = startChatProcess(appPort, stub.getAddress().getPort(), childLog);
            awaitHttpServer(appPort, child, childLog);
            PersistedAssistant recovered = awaitAssistant(sessionId, "FAILED", Duration.ofSeconds(10));
            assertEquals(interrupted.content(), recovered.content());
        } finally {
            if (child != null) {
                child.destroyForcibly();
                child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            stub.stop(0);
            Files.deleteIfExists(childLog);
        }
    }

    private HttpServer startStubServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/rag/retrieve", exchange -> sendJson(exchange, """
                {"code":0,"message":"ok","data":[{"content":"企业平台验收上下文","source":"acceptance","chunkIndex":0}]}
                """));
        server.createContext("/v1/chat/completions", this::streamModelResponse);
        server.setExecutor(Executors.newCachedThreadPool(command -> {
            Thread thread = new Thread(command, "chat-process-acceptance-stub");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        return server;
    }

    private void sendJson(HttpExchange exchange, String body) throws java.io.IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        try (var output = exchange.getResponseBody()) {
            output.write(payload);
        }
    }

    private void streamModelResponse(HttpExchange exchange) throws java.io.IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            for (int index = 1; index <= 50; index++) {
                String event = "data: {\"choices\":[{\"delta\":{\"content\":\"片段" + index + "\"}}]}\n\n";
                output.write(event.getBytes(StandardCharsets.UTF_8));
                output.flush();
                try {
                    Thread.sleep(100);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            output.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException ignored) {
            // The child process is intentionally killed while this response is streaming.
        }
    }

    private Process startChatProcess(int appPort, int stubPort, Path childLog) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(
                java, "-cp", System.getProperty("java.class.path"), "com.example.agentplatform.ChatApplication");
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(childLog.toFile()));
        Map<String, String> environment = builder.environment();
        environment.put("SERVER_PORT", Integer.toString(appPort));
        environment.put("AUTH_JWT_SECRET", JWT_SECRET);
        environment.put("SPRING_DATASOURCE_URL", requiredEnvironment("SPRING_DATASOURCE_URL"));
        environment.put("SPRING_DATASOURCE_USERNAME", System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "root"));
        environment.put("SPRING_DATASOURCE_PASSWORD", System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD", ""));
        environment.put("AGENT_REDIS_ENABLED", "false");
        environment.put("AGENT_MEMORY_ENABLED", "false");
        environment.put("AGENT_QUERY_REWRITE_ENABLED", "false");
        environment.put("AGENT_CHAT_SUMMARY_ENABLED", "false");
        environment.put("AGENT_CHAT_ARCHIVE_ENABLED", "false");
        environment.put("AGENT_CHAT_RECOVERY_INTERVAL_MS", "100");
        environment.put("RAG_BASE_URL", "http://127.0.0.1:" + stubPort + "/api/rag");
        environment.put("DEEPSEEK_API_KEY", "integration-placeholder");
        environment.put("DEEPSEEK_BASE_URL", "http://127.0.0.1:" + stubPort);
        environment.put("DEEPSEEK_MODEL", "acceptance-model");
        environment.put("LOGGING_LEVEL_ROOT", "WARN");
        return builder.start();
    }

    private void awaitHttpServer(int port, Process child, Path childLog) throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(200)).build();
        Instant deadline = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(deadline)) {
            if (!child.isAlive()) {
                throw new AssertionError("chat child exited before startup:\n" + tail(childLog));
            }
            try {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + "/api/chat/session/missing/state"))
                        .timeout(Duration.ofMillis(500)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 401) {
                    return;
                }
            } catch (Exception ignored) {
                Thread.sleep(50);
            }
        }
        throw new AssertionError("chat child did not start:\n" + tail(childLog));
    }

    private HttpResponse<java.io.InputStream> startStream(int port, String sessionId, String streamId) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "sessionId", sessionId,
                "streamId", streamId,
                "clientMessageId", streamId,
                "content", "平台能力是什么",
                "model", "deepseek"));
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:" + port + "/api/chat/stream"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Authorization", "Bearer " + accessToken())
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private PersistedAssistant awaitAssistant(String sessionId, String status, Duration timeout) throws Exception {
        Instant deadline = Instant.now().plus(timeout);
        PersistedAssistant latest = null;
        while (Instant.now().isBefore(deadline)) {
            latest = assistant(sessionId);
            if (latest != null && status.equals(latest.status())) {
                return latest;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("assistant did not reach " + status + ", latest=" + latest);
    }

    private PersistedAssistant assistant(String sessionId) throws Exception {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT id,content,status FROM chat_message
                     WHERE session_id=? AND role='assistant' ORDER BY sequence_no DESC LIMIT 1
                     """)) {
            statement.setString(1, sessionId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? new PersistedAssistant(
                        result.getString("id"), result.getString("content"), result.getString("status")) : null;
            }
        }
    }

    private void backdateAssistant(String messageId) throws Exception {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE chat_message SET update_time=DATE_SUB(UTC_TIMESTAMP(), INTERVAL 6 MINUTE) WHERE id=?")) {
            statement.setString(1, messageId);
            assertEquals(1, statement.executeUpdate());
        }
    }

    private Connection connection() throws Exception {
        return DriverManager.getConnection(
                requiredEnvironment("SPRING_DATASOURCE_URL"),
                System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "root"),
                System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD", ""));
    }

    private String accessToken() throws Exception {
        String header = base64(objectMapper.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", "process-user");
        payload.put("username", "process-user");
        payload.put("role", "USER");
        payload.put("iat", Instant.now().getEpochSecond());
        payload.put("exp", Instant.now().plusSeconds(600).getEpochSecond());
        String signed = header + "." + base64(objectMapper.writeValueAsBytes(payload));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signed + "." + base64(mac.doFinal(signed.getBytes(StandardCharsets.UTF_8)));
    }

    private String base64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required");
        }
        return value;
    }

    private String tail(Path log) throws Exception {
        String value = Files.readString(log);
        return value.substring(Math.max(0, value.length() - 4000));
    }

    private record PersistedAssistant(String id, String content, String status) {
    }
}
