package com.example.agentplatform.auth;

import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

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
        createIndexIfMissing("user_session", "idx_user_session_user_id", "CREATE INDEX idx_user_session_user_id ON user_session(user_id)");
        createIndexIfMissing("user_session", "idx_user_session_status", "CREATE INDEX idx_user_session_status ON user_session(status)");
    }

    private void createIndexIfMissing(String tableName, String indexName, String createSql) {
        if (!indexExists(tableName, indexName)) {
            jdbcTemplate.execute(createSql);
        }
    }

    private boolean indexExists(String tableName, String indexName) {
        try (Connection connection = Objects.requireNonNull(jdbcTemplate.getDataSource()).getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            String catalog = connection.getCatalog();
            List<String> tableNames = List.of(
                    tableName,
                    tableName.toUpperCase(Locale.ROOT),
                    tableName.toLowerCase(Locale.ROOT)
            );
            for (String candidateTable : tableNames) {
                if (indexExists(metadata, catalog, candidateTable, indexName)
                        || indexExists(metadata, null, candidateTable, indexName)) {
                    return true;
                }
            }
            return false;
        } catch (SQLException exception) {
            throw new IllegalStateException("failed to inspect auth schema indexes", exception);
        }
    }

    private boolean indexExists(DatabaseMetaData metadata, String catalog, String tableName, String indexName) throws SQLException {
        try (ResultSet resultSet = metadata.getIndexInfo(catalog, null, tableName, false, false)) {
            while (resultSet.next()) {
                String existingIndexName = resultSet.getString("INDEX_NAME");
                if (indexName.equalsIgnoreCase(existingIndexName)) {
                    return true;
                }
            }
            return false;
        }
    }
}
