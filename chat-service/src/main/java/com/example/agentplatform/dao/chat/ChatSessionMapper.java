package com.example.agentplatform.dao.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

@Mapper
public interface ChatSessionMapper {
    @Update("""
            CREATE TABLE IF NOT EXISTS chat_session (
              id VARCHAR(64) PRIMARY KEY,
              user_id VARCHAR(128),
              title VARCHAR(255) NOT NULL,
              summary TEXT,
              version BIGINT NOT NULL DEFAULT 0,
              next_message_sequence BIGINT NOT NULL DEFAULT 1,
              last_message_sequence BIGINT NOT NULL DEFAULT 0,
              summary_version BIGINT NOT NULL DEFAULT 0,
              summary_up_to_sequence BIGINT NOT NULL DEFAULT 0,
              summary_requested_up_to_sequence BIGINT NOT NULL DEFAULT 0,
              message_count BIGINT NOT NULL DEFAULT 0,
              hot_message_count BIGINT NOT NULL DEFAULT 0,
              archived_up_to_sequence BIGINT NOT NULL DEFAULT 0,
              last_activity_time DATETIME,
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL,
              INDEX idx_chat_session_user_update(user_id, update_time),
              INDEX idx_chat_session_update(update_time),
              INDEX idx_chat_session_archive(last_activity_time, id)
            )
            """)
    public void createSessionTable();

    @Update("ALTER TABLE chat_session ADD COLUMN user_id VARCHAR(128)")
    public void addSessionUserIdColumn();

    @Update("""
            CREATE TABLE IF NOT EXISTS chat_message (
              id VARCHAR(64) PRIMARY KEY,
              session_id VARCHAR(64) NOT NULL,
              sequence_no BIGINT NOT NULL,
              client_message_id VARCHAR(128),
              reply_to_message_id VARCHAR(64),
              role VARCHAR(32) NOT NULL,
              content MEDIUMTEXT NOT NULL,
              token_count INT DEFAULT 0,
              summarized BOOLEAN DEFAULT FALSE,
              status VARCHAR(32) NOT NULL DEFAULT 'COMPLETED',
              content_revision BIGINT NOT NULL DEFAULT 0,
              metadata JSON,
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL,
              UNIQUE INDEX uk_chat_message_sequence(session_id, sequence_no),
              UNIQUE INDEX uk_chat_message_client(session_id, client_message_id),
              INDEX idx_chat_message_session(session_id, create_time),
              INDEX idx_chat_message_status(status, update_time)
            )
            """)
    public void createMessageTable();

    @Select("SELECT GET_LOCK('agent_platform_chat_schema_v2', 60)")
    public int acquireSchemaLock();

    @Select("SELECT RELEASE_LOCK('agent_platform_chat_schema_v2')")
    public int releaseSchemaLock();

    @Update("ALTER TABLE chat_session ADD COLUMN version BIGINT NOT NULL DEFAULT 0")
    public void addSessionVersion();

    @Update("ALTER TABLE chat_session ADD COLUMN next_message_sequence BIGINT NOT NULL DEFAULT 1")
    public void addNextMessageSequence();

    @Update("ALTER TABLE chat_session ADD COLUMN last_message_sequence BIGINT NOT NULL DEFAULT 0")
    public void addLastMessageSequence();

    @Update("ALTER TABLE chat_session ADD COLUMN summary_version BIGINT NOT NULL DEFAULT 0")
    public void addSummaryVersion();

    @Update("ALTER TABLE chat_session ADD COLUMN summary_up_to_sequence BIGINT NOT NULL DEFAULT 0")
    public void addSummaryUpToSequence();

    @Update("ALTER TABLE chat_session ADD COLUMN summary_requested_up_to_sequence BIGINT NOT NULL DEFAULT 0")
    public void addSummaryRequestedUpToSequence();

    @Update("ALTER TABLE chat_session ADD COLUMN message_count BIGINT NOT NULL DEFAULT 0")
    public void addMessageCount();

    @Update("ALTER TABLE chat_session ADD COLUMN hot_message_count BIGINT NOT NULL DEFAULT 0")
    public void addHotMessageCount();

    @Update("ALTER TABLE chat_session ADD COLUMN archived_up_to_sequence BIGINT NOT NULL DEFAULT 0")
    public void addArchivedUpToSequence();

    @Update("ALTER TABLE chat_session ADD COLUMN last_activity_time DATETIME")
    public void addLastActivityTime();

    default void migrateSessionColumns() {
        ignoreExisting(this::addSessionUserIdColumn);
        ignoreExisting(this::addSessionVersion);
        ignoreExisting(this::addNextMessageSequence);
        ignoreExisting(this::addLastMessageSequence);
        ignoreExisting(this::addSummaryVersion);
        ignoreExisting(this::addSummaryUpToSequence);
        ignoreExisting(this::addSummaryRequestedUpToSequence);
        ignoreExisting(this::addMessageCount);
        ignoreExisting(this::addHotMessageCount);
        ignoreExisting(this::addArchivedUpToSequence);
        ignoreExisting(this::addLastActivityTime);
    }

    @Update("ALTER TABLE chat_message ADD COLUMN sequence_no BIGINT")
    public void addMessageSequence();

    @Update("ALTER TABLE chat_message ADD COLUMN client_message_id VARCHAR(128)")
    public void addClientMessageId();

    @Update("ALTER TABLE chat_message ADD COLUMN reply_to_message_id VARCHAR(64)")
    public void addReplyToMessageId();

    @Update("ALTER TABLE chat_message ADD COLUMN status VARCHAR(32) NOT NULL DEFAULT 'COMPLETED'")
    public void addMessageStatus();

    @Update("ALTER TABLE chat_message ADD COLUMN content_revision BIGINT NOT NULL DEFAULT 0")
    public void addContentRevision();

    @Update("ALTER TABLE chat_message ADD COLUMN update_time DATETIME")
    public void addMessageUpdateTime();

    default void migrateMessageColumns() {
        ignoreExisting(this::addMessageSequence);
        ignoreExisting(this::addClientMessageId);
        ignoreExisting(this::addReplyToMessageId);
        ignoreExisting(this::addMessageStatus);
        ignoreExisting(this::addContentRevision);
        ignoreExisting(this::addMessageUpdateTime);
    }

    @Update("""
            UPDATE chat_message message
            JOIN (
              SELECT id, ROW_NUMBER() OVER (PARTITION BY session_id ORDER BY create_time, id) AS sequence_no
              FROM chat_message
            ) ranked ON ranked.id=message.id
            SET message.sequence_no=ranked.sequence_no
            WHERE message.sequence_no IS NULL OR message.sequence_no=0
            """)
    public void backfillMessageSequence();

    @Update("""
            UPDATE chat_message
            SET status=COALESCE(NULLIF(status, ''), 'COMPLETED'),
                content_revision=COALESCE(content_revision, 0),
                update_time=COALESCE(update_time, create_time)
            """)
    public void backfillMessageDefaults();

    default void backfillMessageState() {
        backfillMessageSequence();
        backfillMessageDefaults();
    }

    @Update("""
            UPDATE chat_session session
            LEFT JOIN (
              SELECT session_id, COUNT(*) AS message_count, COALESCE(MAX(sequence_no), 0) AS last_sequence
              FROM chat_message GROUP BY session_id
            ) messages ON messages.session_id=session.id
            SET session.message_count=COALESCE(messages.message_count, 0),
                session.hot_message_count=COALESCE(messages.message_count, 0),
                session.last_message_sequence=COALESCE(messages.last_sequence, 0),
                session.next_message_sequence=COALESCE(messages.last_sequence, 0)+1,
                session.last_activity_time=COALESCE(session.last_activity_time, session.update_time),
                session.summary_up_to_sequence=CASE
                  WHEN session.summary IS NOT NULL AND session.summary<>''
                    THEN GREATEST(COALESCE(messages.last_sequence, 0)-10, 0)
                  ELSE 0 END,
                session.summary_requested_up_to_sequence=CASE
                  WHEN session.summary IS NOT NULL AND session.summary<>''
                    THEN GREATEST(COALESCE(messages.last_sequence, 0)-10, 0)
                  ELSE 0 END
            WHERE session.next_message_sequence=1 AND session.last_message_sequence=0
            """)
    public void backfillSessionState();

    @Update("ALTER TABLE chat_message MODIFY COLUMN sequence_no BIGINT NOT NULL, MODIFY COLUMN update_time DATETIME NOT NULL")
    public void enforceMessageSequence();

    @Update("CREATE UNIQUE INDEX uk_chat_message_sequence ON chat_message(session_id, sequence_no)")
    public void createMessageSequenceIndex();

    @Update("CREATE UNIQUE INDEX uk_chat_message_client ON chat_message(session_id, client_message_id)")
    public void createClientMessageIndex();

    @Update("CREATE INDEX idx_chat_session_archive ON chat_session(last_activity_time, id)")
    public void createSessionArchiveIndex();

    @Update("CREATE INDEX idx_chat_message_status ON chat_message(status, update_time)")
    public void createMessageStatusIndex();

    @Update("CREATE INDEX idx_chat_message_reply ON chat_message(reply_to_message_id)")
    public void createMessageReplyIndex();

    @Update("""
            CREATE TABLE IF NOT EXISTS chat_message_archive (
              id VARCHAR(64) PRIMARY KEY,
              session_id VARCHAR(64) NOT NULL,
              sequence_no BIGINT NOT NULL,
              client_message_id VARCHAR(128),
              reply_to_message_id VARCHAR(64),
              role VARCHAR(32) NOT NULL,
              content MEDIUMTEXT NOT NULL,
              token_count INT DEFAULT 0,
              summarized BOOLEAN DEFAULT FALSE,
              status VARCHAR(32) NOT NULL,
              content_revision BIGINT NOT NULL DEFAULT 0,
              metadata JSON,
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL,
              archived_at DATETIME NOT NULL,
              UNIQUE INDEX uk_chat_archive_sequence(session_id, sequence_no),
              INDEX idx_chat_archive_session(session_id, sequence_no)
            )
            """)
    public void createArchiveTable();

    @Update("CREATE INDEX idx_chat_archive_client ON chat_message_archive(session_id, client_message_id)")
    public void createArchiveClientIndex();

    @Update("CREATE INDEX idx_chat_archive_reply ON chat_message_archive(reply_to_message_id)")
    public void createArchiveReplyIndex();

    private static void ignoreExisting(Runnable migration) {
        try {
            migration.run();
        } catch (RuntimeException exception) {
            String message = String.valueOf(exception.getMessage()).toLowerCase();
            if (!message.contains("duplicate column") && !message.contains("already exists")) {
                throw exception;
            }
        }
    }

    @Select("SELECT * FROM chat_session WHERE id=#{sessionId}")
    public Map<String, Object> findSession(@Param("sessionId") String sessionId);

    @Select("SELECT COUNT(*) FROM chat_session")
    public long countSessions();

    @Insert("""
            INSERT IGNORE INTO chat_session(
              id,user_id,title,summary,version,next_message_sequence,last_message_sequence,
              summary_version,summary_up_to_sequence,summary_requested_up_to_sequence,
              message_count,hot_message_count,archived_up_to_sequence,last_activity_time,create_time,update_time
            ) VALUES (
              #{id},#{userId},#{title},'',0,1,0,0,0,0,0,0,0,#{now},#{now},#{now}
            )
            """)
    public int insertEnterpriseSession(@Param("id") String id, @Param("userId") String userId,
                                       @Param("title") String title, @Param("now") Timestamp now);

    @Select("""
            SELECT * FROM (
              SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
                     token_count,summarized,status,content_revision,metadata,create_time,update_time
              FROM chat_message WHERE session_id=#{sessionId} AND client_message_id=#{clientMessageId}
              UNION
              SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
                     token_count,summarized,status,content_revision,metadata,create_time,update_time
              FROM chat_message_archive WHERE session_id=#{sessionId} AND client_message_id=#{clientMessageId}
            ) messages ORDER BY sequence_no DESC LIMIT 1
            """)
    public Map<String, Object> findMessageByClientId(@Param("sessionId") String sessionId, @Param("clientMessageId") String clientMessageId);

    @Select("""
            SELECT * FROM (
              SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
                     token_count,summarized,status,content_revision,metadata,create_time,update_time
              FROM chat_message WHERE reply_to_message_id=#{messageId} AND role='assistant'
              UNION
              SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
                     token_count,summarized,status,content_revision,metadata,create_time,update_time
              FROM chat_message_archive WHERE reply_to_message_id=#{messageId} AND role='assistant'
            ) messages ORDER BY sequence_no DESC LIMIT 1
            """)
    public Map<String, Object> findReplyToMessage(@Param("messageId") String messageId);

    @Select("""
            SELECT * FROM (
              SELECT * FROM chat_message WHERE session_id=#{sessionId}
              ORDER BY sequence_no DESC LIMIT #{limit}
            ) recent ORDER BY sequence_no ASC
            """)
    public List<Map<String, Object>> loadRecentMessages(@Param("sessionId") String sessionId, @Param("limit") int limit);

    @Update("""
            UPDATE chat_session
            SET last_message_sequence=next_message_sequence,
                next_message_sequence=next_message_sequence+1,
                message_count=message_count+1,
                hot_message_count=hot_message_count+1,
                version=version+1,
                update_time=#{now},
                last_activity_time=#{now}
            WHERE id=#{sessionId} AND user_id=#{userId} AND version=#{expectedVersion}
            """)
    public int advanceSessionForAppend(@Param("sessionId") String sessionId, @Param("userId") String userId,
                                       @Param("expectedVersion") long expectedVersion, @Param("now") Timestamp now);

    @Insert("""
            INSERT INTO chat_message(
              id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
              token_count,summarized,status,content_revision,metadata,create_time,update_time
            ) VALUES (
              #{id},#{sessionId},#{sequenceNo},#{clientMessageId},#{replyToMessageId},#{role},#{content},
              #{tokenCount},false,#{status},#{contentRevision},#{metadataJson},#{createTime},#{updateTime}
            )
            """)
    public int insertMessage(ChatMessageInsert message);

    @Update("""
            UPDATE chat_message
            SET content=#{content}, token_count=#{tokenCount}, content_revision=content_revision+1,
                update_time=#{now}
            WHERE id=#{messageId} AND status='GENERATING' AND content_revision=#{expectedRevision}
            """)
    public int updateGeneratingSnapshot(@Param("messageId") String messageId,
                                        @Param("expectedRevision") long expectedRevision,
                                        @Param("content") String content,
                                        @Param("tokenCount") int tokenCount,
                                        @Param("now") Timestamp now);

    @Update("""
            UPDATE chat_message
            SET content=#{content}, token_count=#{tokenCount}, status=#{status}, metadata=#{metadataJson},
                content_revision=content_revision+1, update_time=#{now}
            WHERE id=#{messageId} AND status='GENERATING' AND content_revision=#{expectedRevision}
            """)
    public int finishGenerating(@Param("messageId") String messageId,
                                @Param("expectedRevision") long expectedRevision,
                                @Param("content") String content,
                                @Param("tokenCount") int tokenCount,
                                @Param("status") String status,
                                @Param("metadataJson") String metadataJson,
                                @Param("now") Timestamp now);

    @Update("""
            UPDATE chat_message SET status='FAILED', update_time=#{now}, content_revision=content_revision+1
            WHERE status='GENERATING' AND update_time < #{cutoff}
            """)
    public int failStaleGenerating(@Param("cutoff") Timestamp cutoff, @Param("now") Timestamp now);

    @Select("""
            SELECT session.version,
                   session.summary_requested_up_to_sequence,
                   GREATEST(session.last_message_sequence - 20, 0) AS candidate_up_to,
                   COUNT(message.id) AS candidate_count,
                   COALESCE(SUM(message.token_count), 0) AS candidate_tokens
            FROM chat_session session
            LEFT JOIN chat_message message
              ON message.session_id=session.id
             AND message.sequence_no > session.summary_up_to_sequence
             AND message.sequence_no <= GREATEST(session.last_message_sequence - 20, 0)
             AND message.status <> 'GENERATING'
            WHERE session.id=#{sessionId}
            GROUP BY session.id, session.version, session.summary_requested_up_to_sequence,
                     session.last_message_sequence
            """)
    public Map<String, Object> findSummaryCandidate(@Param("sessionId") String sessionId);

    @Update("""
            UPDATE chat_session
            SET summary_requested_up_to_sequence=#{upToSequence}, version=version+1
            WHERE id=#{sessionId} AND version=#{expectedVersion}
              AND summary_requested_up_to_sequence < #{upToSequence}
            """)
    public int raiseSummaryRequested(@Param("sessionId") String sessionId,
                                     @Param("expectedVersion") long expectedVersion,
                                     @Param("upToSequence") long upToSequence);

    @Select("""
            SELECT * FROM chat_message
            WHERE session_id=#{sessionId} AND sequence_no>#{afterSequence} AND sequence_no<=#{upToSequence}
              AND status<>'GENERATING'
            ORDER BY sequence_no
            """)
    public List<Map<String, Object>> loadMessagesRange(@Param("sessionId") String sessionId,
                                                       @Param("afterSequence") long afterSequence,
                                                       @Param("upToSequence") long upToSequence);

    @Update("""
            UPDATE chat_session
            SET summary=#{summary}, summary_up_to_sequence=#{upToSequence},
                summary_version=summary_version+1, version=version+1, update_time=#{now}
            WHERE id=#{sessionId} AND version=#{expectedVersion}
              AND summary_up_to_sequence < #{upToSequence}
              AND summary_requested_up_to_sequence >= #{upToSequence}
            """)
    public int updateSummaryCas(@Param("sessionId") String sessionId,
                                @Param("expectedVersion") long expectedVersion,
                                @Param("upToSequence") long upToSequence,
                                @Param("summary") String summary,
                                @Param("now") Timestamp now);

    @Select("""
            SELECT id AS session_id, summary_requested_up_to_sequence AS up_to_sequence
            FROM chat_session
            WHERE summary_requested_up_to_sequence > summary_up_to_sequence
            ORDER BY update_time LIMIT #{limit}
            """)
    public List<Map<String, Object>> findPendingSummaryTasks(@Param("limit") int limit);

    @Select("""
            SELECT * FROM (
              SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
                     token_count,summarized,status,content_revision,metadata,create_time,update_time
              FROM chat_message WHERE session_id=#{sessionId} AND sequence_no<#{beforeSequence}
              UNION
              SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,
                     token_count,summarized,status,content_revision,metadata,create_time,update_time
              FROM chat_message_archive WHERE session_id=#{sessionId} AND sequence_no<#{beforeSequence}
            ) messages
            ORDER BY sequence_no DESC LIMIT #{limit}
            """)
    public List<Map<String, Object>> loadUnifiedMessagePage(@Param("sessionId") String sessionId,
                                                            @Param("beforeSequence") long beforeSequence,
                                                            @Param("limit") int limit);

    @Select("""
            SELECT * FROM chat_session FORCE INDEX (idx_chat_session_archive)
            WHERE hot_message_count>500 OR last_activity_time<#{idleBefore}
            ORDER BY last_activity_time, id
            LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    public List<Map<String, Object>> lockArchiveCandidates(@Param("idleBefore") Timestamp idleBefore,
                                                           @Param("limit") int limit);

    @Insert("""
            INSERT IGNORE INTO chat_message_archive(
              id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,token_count,
              summarized,status,content_revision,metadata,create_time,update_time,archived_at
            )
            SELECT id,session_id,sequence_no,client_message_id,reply_to_message_id,role,content,token_count,
                   summarized,status,content_revision,metadata,create_time,update_time,#{archivedAt}
            FROM chat_message
            WHERE session_id=#{sessionId} AND sequence_no<=#{upToSequence}
              AND status IN ('COMPLETED','CANCELLED','FAILED')
            ORDER BY sequence_no LIMIT #{limit}
            """)
    public int archiveMessages(@Param("sessionId") String sessionId,
                               @Param("upToSequence") long upToSequence,
                               @Param("limit") int limit,
                               @Param("archivedAt") Timestamp archivedAt);

    @Delete("""
            DELETE FROM chat_message WHERE id IN (
              SELECT id FROM (
                SELECT hot.id
                FROM chat_message hot
                JOIN chat_message_archive archived ON archived.id=hot.id
                WHERE hot.session_id=#{sessionId} AND hot.sequence_no<=#{upToSequence}
                ORDER BY hot.sequence_no LIMIT #{limit}
              ) archived_hot
            )
            """)
    public int deleteArchivedHotMessages(@Param("sessionId") String sessionId,
                                         @Param("upToSequence") long upToSequence,
                                         @Param("limit") int limit);

    @Select("SELECT MAX(sequence_no) FROM chat_message_archive WHERE session_id=#{sessionId}")
    public Long maxArchivedSequence(@Param("sessionId") String sessionId);

    @Update("""
            UPDATE chat_session
            SET hot_message_count=GREATEST(hot_message_count-#{archivedCount}, 0),
                archived_up_to_sequence=GREATEST(archived_up_to_sequence, #{archivedUpTo}),
                version=version+1, update_time=#{now}
            WHERE id=#{sessionId} AND version=#{expectedVersion}
            """)
    public int updateArchiveWatermark(@Param("sessionId") String sessionId,
                                      @Param("expectedVersion") long expectedVersion,
                                      @Param("archivedCount") long archivedCount,
                                      @Param("archivedUpTo") long archivedUpTo,
                                      @Param("now") Timestamp now);

    @Update("""
            UPDATE chat_session
            SET summary=#{summary},
                summary_up_to_sequence=GREATEST(last_message_sequence-10, 0),
                summary_requested_up_to_sequence=GREATEST(last_message_sequence-10, 0)
            WHERE id=#{sessionId}
            """)
    public int updateImportedSummary(@Param("sessionId") String sessionId, @Param("summary") String summary);
}
