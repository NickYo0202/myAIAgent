package com.example.agentplatform.dao.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "auth.jwt.secret=integration-only-placeholder-value-32",
        "agent.chat.persistence.summary-enabled=false",
        "agent.chat.persistence.archive-enabled=false",
        "agent.redis.enabled=false",
        "agent.memory.enabled=false"
})
@EnabledIfEnvironmentVariable(named = "CHAT_SCHEMA_MIGRATION_IT", matches = "true")
class ChatSchemaMigrationIntegrationTest {
    @BeforeAll
    static void createLegacySchema() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                requiredEnvironment("SPRING_DATASOURCE_URL"),
                System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "root"),
                System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD", ""));
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS chat_message_archive");
            statement.execute("DROP TABLE IF EXISTS chat_message");
            statement.execute("DROP TABLE IF EXISTS chat_session");
            statement.execute("""
                    CREATE TABLE chat_session (
                      id VARCHAR(64) PRIMARY KEY,
                      user_id VARCHAR(128),
                      title VARCHAR(255) NOT NULL,
                      summary TEXT,
                      create_time DATETIME NOT NULL,
                      update_time DATETIME NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE chat_message (
                      id VARCHAR(64) PRIMARY KEY,
                      session_id VARCHAR(64) NOT NULL,
                      role VARCHAR(32) NOT NULL,
                      content MEDIUMTEXT NOT NULL,
                      token_count INT DEFAULT 0,
                      summarized BOOLEAN DEFAULT FALSE,
                      metadata JSON,
                      create_time DATETIME NOT NULL
                    )
                    """);
            statement.execute("""
                    INSERT INTO chat_session(id,user_id,title,summary,create_time,update_time)
                    VALUES('legacy-session','legacy-user','legacy','旧摘要','2026-01-01 00:00:00','2026-01-01 00:00:02')
                    """);
            statement.execute("""
                    INSERT INTO chat_message(id,session_id,role,content,token_count,summarized,metadata,create_time)
                    VALUES
                      ('legacy-message-1','legacy-session','user','first',1,FALSE,JSON_OBJECT(),'2026-01-01 00:00:01'),
                      ('legacy-message-2','legacy-session','assistant','second',1,FALSE,JSON_OBJECT(),'2026-01-01 00:00:02')
                    """);
        }
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ChatSchemaInitializer schemaInitializer;

    @Test
    void oldTablesAreBackfilledIdempotentlyByCreateTimeAndId() {
        schemaInitializer.initialize();
        List<Long> sequences = jdbcTemplate.queryForList(
                "SELECT sequence_no FROM chat_message WHERE session_id='legacy-session' ORDER BY sequence_no", Long.class);
        assertEquals(List.of(1L, 2L), sequences);
        assertEquals(3L, jdbcTemplate.queryForObject(
                "SELECT next_message_sequence FROM chat_session WHERE id='legacy-session'", Long.class));
        assertEquals(2L, jdbcTemplate.queryForObject(
                "SELECT last_message_sequence FROM chat_session WHERE id='legacy-session'", Long.class));
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT summary_up_to_sequence FROM chat_session WHERE id='legacy-session'", Long.class));
        assertEquals(2L, jdbcTemplate.queryForObject(
                "SELECT hot_message_count FROM chat_session WHERE id='legacy-session'", Long.class));
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT update_time FROM chat_message WHERE id='legacy-message-1'", Object.class));
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required");
        }
        return value;
    }
}
