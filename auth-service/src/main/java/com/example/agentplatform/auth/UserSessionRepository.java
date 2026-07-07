package com.example.agentplatform.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
class UserSessionRepository {
    private static final RowMapper<UserSession> SESSION_ROW_MAPPER = (rs, rowNum) -> {
        Timestamp revokedAt = rs.getTimestamp("revoked_at");
        return new UserSession(
                rs.getLong("id"),
                rs.getString("session_id"),
                rs.getString("user_id"),
                rs.getString("refresh_token_hash"),
                rs.getString("status"),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("create_time").toInstant(),
                rs.getTimestamp("update_time").toInstant(),
                revokedAt == null ? null : revokedAt.toInstant()
        );
    };

    private final JdbcTemplate jdbcTemplate;

    UserSessionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    void insert(String sessionId, String userId, String refreshTokenHash, Instant expiresAt, Instant now) {
        jdbcTemplate.update("""
                        INSERT INTO user_session (
                          session_id, user_id, refresh_token_hash, status, expires_at, create_time, update_time, revoked_at
                        ) VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, NULL)
                        """,
                sessionId,
                userId,
                refreshTokenHash,
                Timestamp.from(expiresAt),
                Timestamp.from(now),
                Timestamp.from(now)
        );
    }

    Optional<UserSession> findActiveByRefreshTokenHash(String refreshTokenHash) {
        List<UserSession> results = jdbcTemplate.query(
                "SELECT * FROM user_session WHERE refresh_token_hash = ? AND status = 'ACTIVE'",
                SESSION_ROW_MAPPER,
                refreshTokenHash
        );
        return results.stream().findFirst();
    }

    void revokeByRefreshTokenHash(String refreshTokenHash, Instant now) {
        jdbcTemplate.update("""
                        UPDATE user_session
                        SET status = 'REVOKED', update_time = ?, revoked_at = ?
                        WHERE refresh_token_hash = ? AND status = 'ACTIVE'
                        """,
                Timestamp.from(now),
                Timestamp.from(now),
                refreshTokenHash
        );
    }

    int revokeById(long id, Instant now) {
        return jdbcTemplate.update("""
                        UPDATE user_session
                        SET status = 'REVOKED', update_time = ?, revoked_at = ?
                        WHERE id = ? AND status = 'ACTIVE'
                        """,
                Timestamp.from(now),
                Timestamp.from(now),
                id
        );
    }

    void revokeAllByUserId(String userId, Instant now) {
        jdbcTemplate.update("""
                        UPDATE user_session
                        SET status = 'REVOKED', update_time = ?, revoked_at = ?
                        WHERE user_id = ? AND status = 'ACTIVE'
                        """,
                Timestamp.from(now),
                Timestamp.from(now),
                userId
        );
    }
}
