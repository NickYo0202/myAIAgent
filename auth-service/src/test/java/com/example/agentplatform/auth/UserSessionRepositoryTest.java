package com.example.agentplatform.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth_session_repository;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "auth.jwt.secret=test-secret-1234567890-test-secret-1234567890"
})
class UserSessionRepositoryTest {
    @Autowired
    private UserSessionRepository userSessionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DELETE FROM user_session");
        jdbcTemplate.execute("DELETE FROM user_account");
    }

    @Test
    void revokeByIdReturnsZeroWhenSessionWasAlreadyRevoked() {
        Instant now = Instant.now();
        userSessionRepository.insert("session-1", "user-1", "hash-1", now.plusSeconds(3600), now);
        long id = jdbcTemplate.queryForObject(
                "SELECT id FROM user_session WHERE session_id = ?",
                Long.class,
                "session-1"
        );

        assertThat(userSessionRepository.revokeById(id, now.plusSeconds(1))).isEqualTo(1);
        assertThat(userSessionRepository.revokeById(id, now.plusSeconds(2))).isZero();
    }
}
