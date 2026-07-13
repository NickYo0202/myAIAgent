package com.example.agentplatform.dao.chat;

import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.example.agentplatform.domain.chat.ChatMessagePage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DataAccessException;

import java.time.Instant;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.sql.Timestamp;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "auth.jwt.secret=integration-only-placeholder-value-32",
        "agent.chat.persistence.summary-enabled=false",
        "agent.chat.persistence.archive-enabled=false",
        "agent.memory.enabled=false"
})
@EnabledIfEnvironmentVariable(named = "CHAT_MYSQL_IT", matches = "true")
class ChatMysqlIntegrationTest {
    @Test
    void concurrentAppendsReloadVersionAtReadCommittedAndKeepSequenceUnique() throws Exception {
        String suffix = UUID.randomUUID().toString();
        String sessionId = "cas-session-" + suffix;
        String userId = "cas-user-" + suffix;
        repository.ensureSession(sessionId, "cas", userId);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                start.await();
                return repository.appendCompleted(new AppendChatMessageCommand(
                        sessionId, userId, "user", "first", 1, "cas-client-1", null, Map.of(), Instant.now()));
            });
            var second = executor.submit(() -> {
                start.await();
                return repository.appendCompleted(new AppendChatMessageCommand(
                        sessionId, userId, "user", "second", 1, "cas-client-2", null, Map.of(), Instant.now()));
            });
            start.countDown();

            assertEquals(Set.of(1L, 2L), Set.of(first.get().sequenceNo(), second.get().sequenceNo()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Autowired
    private ChatPersistenceRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ChatSessionMapper mapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void schemaAppendIdempotencyStreamingCasAndUnifiedHistoryWorkOnMysql84() {
        String suffix = UUID.randomUUID().toString();
        String sessionId = "it-session-" + suffix;
        String userId = "it-user-" + suffix;
        repository.ensureSession(sessionId, "integration", userId);

        ChatMessage user = repository.appendCompleted(new AppendChatMessageCommand(
                sessionId, userId, "user", "hello", 1, "client-1", null, Map.of(), Instant.now()));
        ChatMessage duplicate = repository.appendCompleted(new AppendChatMessageCommand(
                sessionId, userId, "user", "hello", 1, "client-1", null, Map.of(), Instant.now()));
        assertEquals(user.id(), duplicate.id());

        ChatMessage assistant = repository.createGenerating(new AppendChatMessageCommand(
                sessionId, userId, "assistant", "", 0, null, user.id(), Map.of(), Instant.now()));
        long revision = repository.updateGeneratingSnapshot(assistant.id(), 0, "partial", 1);
        repository.finishGenerating(assistant.id(), revision, "complete", 1, "COMPLETED", Map.of("it", true));

        ChatMessagePage page = repository.messagePage(sessionId, null, 50);
        assertEquals(2, page.items().size());
        assertEquals("complete", page.items().get(1).content());
        assertEquals("COMPLETED", page.items().get(1).status());
        assertTrue(repository.findReplyToMessage(user.id()).isPresent());

        Integer archiveTable = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='chat_message_archive'",
                Integer.class);
        assertEquals(1, archiveTable);
        Long version = jdbcTemplate.queryForObject("SELECT version FROM chat_session WHERE id=?", Long.class, sessionId);
        assertNotNull(version);
        assertTrue(version >= 2);
    }

    @Test
    void archiveMovesOnlyCoveredTerminalRowsAndUnifiedCursorHasNoGapOrDuplicate() {
        String suffix = UUID.randomUUID().toString();
        String sessionId = "archive-session-" + suffix;
        String userId = "archive-user-" + suffix;
        repository.ensureSession(sessionId, "archive", userId);
        Timestamp now = Timestamp.from(Instant.now());
        List<Object[]> rows = new ArrayList<>();
        for (long sequence = 1; sequence <= 510; sequence++) {
            rows.add(new Object[]{"archive-message-" + suffix + "-" + sequence, sessionId, sequence,
                    sequence == 1 ? "archive-client" : null,
                    sequence == 2 ? "archive-message-" + suffix + "-1" : null,
                    sequence % 2 == 0 ? "assistant" : "user", "message-" + sequence, now, now});
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO chat_message(
                  id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,token_count,summarized,status,content_revision,
                  metadata,create_time,update_time
                ) VALUES (?,?,?,?,?,?,?,1,false,'COMPLETED',0,'{}',?,?)
                """, rows);
        jdbcTemplate.update("""
                UPDATE chat_session SET version=1,next_message_sequence=511,last_message_sequence=510,
                  summary_up_to_sequence=410,summary_requested_up_to_sequence=410,
                  message_count=510,hot_message_count=510,last_activity_time=? WHERE id=?
                """, now, sessionId);

        assertEquals(410, repository.archiveEligibleBatch(now.toInstant()));
        assertEquals(410, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM chat_message_archive WHERE session_id=?", Integer.class, sessionId));
        assertEquals(100, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id=?", Integer.class, sessionId));
        ChatMessage archivedUser = repository.findMessageByClientId(sessionId, "archive-client").orElseThrow();
        assertEquals(1L, archivedUser.sequenceNo());
        assertEquals(2L, repository.findReplyToMessage(archivedUser.id()).orElseThrow().sequenceNo());

        ChatMessagePage first = repository.messagePage(sessionId, null, 200);
        assertEquals(200, first.items().size());
        assertEquals(311L, first.items().get(0).sequenceNo());
        assertEquals(510L, first.items().get(199).sequenceNo());
        assertEquals(200, first.items().stream().map(ChatMessage::sequenceNo).distinct().count());
        ChatMessagePage second = repository.messagePage(sessionId, first.nextBeforeSequence(), 200);
        assertEquals(200, second.items().size());
        assertEquals(111L, second.items().get(0).sequenceNo());
        assertEquals(310L, second.items().get(199).sequenceNo());
    }

    @Test
    void concurrentArchiveWorkersSkipLockedSessionsAndBothMakeProgress() throws Exception {
        String suffix = UUID.randomUUID().toString();
        String prefix = "archive-workers-" + suffix + "-";
        Timestamp now = Timestamp.from(Instant.now());
        for (int index = 0; index < 21; index++) {
            String sessionId = prefix + index;
            String userId = "archive-worker-user-" + suffix;
            repository.ensureSession(sessionId, "archive workers", userId);
            jdbcTemplate.update("""
                    INSERT INTO chat_message(
                      id,session_id,sequence_no,role,content,token_count,summarized,status,content_revision,
                      metadata,create_time,update_time
                    ) VALUES (?,?,1,'user','eligible',1,false,'COMPLETED',0,'{}',?,?)
                    """, "archive-worker-message-" + suffix + "-" + index, sessionId, now, now);
            Timestamp activityTime = Timestamp.from(now.toInstant().plusSeconds(index));
            jdbcTemplate.update("""
                    UPDATE chat_session SET version=1,next_message_sequence=502,last_message_sequence=501,
                      summary_up_to_sequence=401,summary_requested_up_to_sequence=401,
                      message_count=501,hot_message_count=501,last_activity_time=? WHERE id=?
                    """, activityTime, sessionId);
        }

        CountDownLatch firstWorkerLocked = new CountDownLatch(1);
        CountDownLatch releaseFirstWorker = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
                return transaction.execute(status -> {
                List<Map<String, Object>> locked = mapper.lockArchiveCandidates(
                        Timestamp.from(now.toInstant().minusSeconds(31L * 24 * 60 * 60)), 20);
                assertEquals(20, locked.size());
                firstWorkerLocked.countDown();
                try {
                    assertTrue(releaseFirstWorker.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
                return repository.archiveEligibleBatch(now.toInstant());
                });
            });
            assertTrue(firstWorkerLocked.await(5, TimeUnit.SECONDS));
            var second = executor.submit(() -> repository.archiveEligibleBatch(now.toInstant()));
            int secondArchived = second.get(5, TimeUnit.SECONDS);
            releaseFirstWorker.countDown();
            int firstArchived = first.get(5, TimeUnit.SECONDS);

            assertTrue(firstArchived > 0);
            assertTrue(secondArchived > 0);
            assertEquals(21, firstArchived + secondArchived);
            assertEquals(21, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM chat_message_archive WHERE session_id LIKE ?", Integer.class, prefix + "%"));
        } finally {
            releaseFirstWorker.countDown();
            executor.shutdownNow();
            jdbcTemplate.update("UPDATE chat_session SET hot_message_count=0 WHERE id LIKE ?", prefix + "%");
        }
    }

    @Test
    void archiveTransactionRollsBackCopyAndDeleteWhenWatermarkCasFails() {
        String suffix = UUID.randomUUID().toString();
        String sessionId = "archive-rollback-" + suffix;
        String userId = "archive-rollback-user-" + suffix;
        String messageId = "archive-rollback-message-" + suffix;
        String trigger = "fail_archive_" + suffix.substring(0, 8).replace('-', '_');
        Timestamp now = Timestamp.from(Instant.now());
        repository.ensureSession(sessionId, "archive rollback", userId);
        jdbcTemplate.update("""
                INSERT INTO chat_message(
                  id,session_id,sequence_no,role,content,token_count,summarized,status,content_revision,
                  metadata,create_time,update_time
                ) VALUES (?,?,1,'user','must rollback',1,false,'COMPLETED',0,'{}',?,?)
                """, messageId, sessionId, now, now);
        jdbcTemplate.update("""
                UPDATE chat_session SET version=1,next_message_sequence=502,last_message_sequence=501,
                  summary_up_to_sequence=401,summary_requested_up_to_sequence=401,
                  message_count=501,hot_message_count=501,last_activity_time=? WHERE id=?
                """, now, sessionId);
        jdbcTemplate.execute("""
                CREATE TRIGGER %s BEFORE UPDATE ON chat_session FOR EACH ROW
                BEGIN
                  IF NEW.id='%s' AND NEW.archived_up_to_sequence > OLD.archived_up_to_sequence THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='forced archive rollback';
                  END IF;
                END
                """.formatted(trigger, sessionId));
        try {
            assertThrows(DataAccessException.class, () -> repository.archiveEligibleBatch(now.toInstant()));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM chat_message WHERE session_id=?", Integer.class, sessionId));
            assertEquals(0, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM chat_message_archive WHERE session_id=?", Integer.class, sessionId));
            assertEquals(501L, jdbcTemplate.queryForObject(
                    "SELECT hot_message_count FROM chat_session WHERE id=?", Long.class, sessionId));
            assertEquals(0L, jdbcTemplate.queryForObject(
                    "SELECT archived_up_to_sequence FROM chat_session WHERE id=?", Long.class, sessionId));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + trigger);
            jdbcTemplate.update("UPDATE chat_session SET hot_message_count=0 WHERE id=?", sessionId);
        }
    }
}
