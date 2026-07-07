package com.example.agentplatform.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
class UserAccountRepository {
    private static final RowMapper<UserAccount> USER_ROW_MAPPER = (rs, rowNum) -> new UserAccount(
            rs.getString("user_id"),
            rs.getString("username"),
            rs.getString("password_hash"),
            rs.getString("display_name"),
            rs.getString("role"),
            rs.getString("status"),
            rs.getTimestamp("create_time").toInstant(),
            rs.getTimestamp("update_time").toInstant()
    );

    private final JdbcTemplate jdbcTemplate;

    UserAccountRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    Optional<UserAccount> findByUsername(String username) {
        return queryOne("SELECT * FROM user_account WHERE username = ?", username);
    }

    Optional<UserAccount> findByUserId(String userId) {
        return queryOne("SELECT * FROM user_account WHERE user_id = ?", userId);
    }

    void insert(UserAccount userAccount) {
        jdbcTemplate.update("""
                        INSERT INTO user_account (
                          user_id, username, password_hash, display_name, role, status, create_time, update_time
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                userAccount.userId(),
                userAccount.username(),
                userAccount.passwordHash(),
                userAccount.displayName(),
                userAccount.role(),
                userAccount.status(),
                Timestamp.from(userAccount.createTime()),
                Timestamp.from(userAccount.updateTime())
        );
    }

    void updateDisplayName(String userId, String displayName, Instant now) {
        jdbcTemplate.update(
                "UPDATE user_account SET display_name = ?, update_time = ? WHERE user_id = ?",
                displayName,
                Timestamp.from(now),
                userId
        );
    }

    void updatePassword(String userId, String passwordHash, Instant now) {
        jdbcTemplate.update(
                "UPDATE user_account SET password_hash = ?, update_time = ? WHERE user_id = ?",
                passwordHash,
                Timestamp.from(now),
                userId
        );
    }

    private Optional<UserAccount> queryOne(String sql, Object... args) {
        List<UserAccount> results = jdbcTemplate.query(sql, USER_ROW_MAPPER, args);
        return results.stream().findFirst();
    }
}
