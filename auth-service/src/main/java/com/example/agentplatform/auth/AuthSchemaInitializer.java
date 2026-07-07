package com.example.agentplatform.auth;

import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class AuthSchemaInitializer implements ApplicationRunner {
    private final JdbcTemplate jdbcTemplate;

    AuthSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS user_account (
                  user_id VARCHAR(128) PRIMARY KEY,
                  username VARCHAR(64) NOT NULL UNIQUE,
                  password_hash VARCHAR(128) NOT NULL,
                  display_name VARCHAR(128) NOT NULL,
                  role VARCHAR(32) NOT NULL,
                  status VARCHAR(32) NOT NULL,
                  create_time TIMESTAMP NOT NULL,
                  update_time TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS user_session (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  session_id VARCHAR(128) NOT NULL UNIQUE,
                  user_id VARCHAR(128) NOT NULL,
                  refresh_token_hash VARCHAR(128) NOT NULL UNIQUE,
                  status VARCHAR(32) NOT NULL,
                  expires_at TIMESTAMP NOT NULL,
                  create_time TIMESTAMP NOT NULL,
                  update_time TIMESTAMP NOT NULL,
                  revoked_at TIMESTAMP NULL
                )
                """);
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_user_session_user_id ON user_session(user_id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_user_session_status ON user_session(status)");
    }
}
