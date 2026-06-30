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

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

@Mapper
public interface LongTermMemoryMapper {
    @Update("""
            CREATE TABLE IF NOT EXISTS user_memory (
              id BIGINT PRIMARY KEY AUTO_INCREMENT,
              user_id VARCHAR(128) NOT NULL,
              memory_type VARCHAR(64) NOT NULL,
              content TEXT NOT NULL,
              summary VARCHAR(512),
              vector_id VARCHAR(128),
              collection_name VARCHAR(128),
              importance_score DOUBLE DEFAULT 0,
              confidence_score DOUBLE DEFAULT 0,
              status VARCHAR(32) DEFAULT 'ACTIVE',
              scope_type VARCHAR(32) DEFAULT 'USER',
              scope_id VARCHAR(128) DEFAULT 'default',
              source_session_id VARCHAR(128),
              source_message_id VARCHAR(128),
              source_type VARCHAR(64),
              access_count INT DEFAULT 0,
              last_access_time DATETIME,
              expire_time DATETIME,
              replaced_by BIGINT,
              version INT DEFAULT 1,
              metadata JSON,
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL,
              INDEX idx_user_status(user_id, status),
              INDEX idx_user_type_status(user_id, memory_type, status),
              INDEX idx_scope_status(scope_type, scope_id, status),
              INDEX idx_vector_id(vector_id)
            )
            """)
    public void createMemoryTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS user_memory_log (
              id BIGINT PRIMARY KEY AUTO_INCREMENT,
              memory_id BIGINT,
              action VARCHAR(64) NOT NULL,
              operator VARCHAR(64),
              before_content TEXT,
              after_content TEXT,
              create_time DATETIME NOT NULL,
              INDEX idx_memory_log_memory(memory_id)
            )
            """)
    public void createMemoryLogTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS user_memory_setting (
              user_id VARCHAR(128) PRIMARY KEY,
              enable_write BOOLEAN NOT NULL DEFAULT TRUE,
              enable_recall BOOLEAN NOT NULL DEFAULT TRUE,
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL
            )
            """)
    public void createMemorySettingTable();

    @Update("ALTER TABLE user_memory ADD COLUMN summary VARCHAR(512)")
    public void addSummaryColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN collection_name VARCHAR(128)")
    public void addCollectionNameColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN confidence_score DOUBLE DEFAULT 0")
    public void addConfidenceScoreColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN status VARCHAR(32) DEFAULT 'ACTIVE'")
    public void addStatusColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN scope_type VARCHAR(32) DEFAULT 'USER'")
    public void addScopeTypeColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN scope_id VARCHAR(128) DEFAULT 'default'")
    public void addScopeIdColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN source_type VARCHAR(64)")
    public void addSourceTypeColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN access_count INT DEFAULT 0")
    public void addAccessCountColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN last_access_time DATETIME")
    public void addLastAccessTimeColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN expire_time DATETIME")
    public void addExpireTimeColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN replaced_by BIGINT")
    public void addReplacedByColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN version INT DEFAULT 1")
    public void addVersionColumn();

    @Update("ALTER TABLE user_memory ADD COLUMN metadata JSON")
    public void addMetadataColumn();

    @Insert("""
            INSERT INTO user_memory (
              user_id, memory_type, content, summary, importance_score, confidence_score, status,
              scope_type, scope_id, source_session_id, source_message_id, source_type, expire_time, version, metadata,
              create_time, update_time
            ) VALUES (
              #{userId}, #{memoryType}, #{content}, #{summary}, #{importanceScore}, #{confidenceScore}, 'PENDING_VECTOR',
              #{scopeType}, #{scopeId}, #{sourceSessionId}, #{sourceMessageId}, #{sourceType}, #{expireTime}, #{version}, #{metadata},
              #{createTime}, #{updateTime}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    public int insertMemory(LongTermMemoryInsertRow row);

    @Select("SELECT * FROM user_memory WHERE user_id = #{userId} AND id = #{id}")
    public List<Map<String, Object>> findById(@Param("userId") String userId, @Param("id") long id);

    @Select("SELECT * FROM user_memory WHERE user_id = #{userId} AND status = #{status} ORDER BY update_time DESC, id DESC")
    public List<Map<String, Object>> list(@Param("userId") String userId, @Param("status") String status);

    @Select("SELECT * FROM user_memory WHERE status = 'PENDING_VECTOR' ORDER BY update_time ASC, id ASC LIMIT #{limit}")
    public List<Map<String, Object>> listPending(@Param("limit") int limit);

    @Select("SELECT * FROM user_memory WHERE user_id = #{userId} ORDER BY update_time DESC, id DESC")
    public List<Map<String, Object>> listAll(@Param("userId") String userId);

    @Select("SELECT * FROM user_memory WHERE user_id = #{userId} AND status IN ('ACTIVE','DECAY') AND expire_time IS NOT NULL AND expire_time <= #{now} ORDER BY id")
    public List<Map<String, Object>> listExpirable(@Param("userId") String userId, @Param("now") Timestamp now);

    @Select("""
            SELECT * FROM user_memory
            WHERE user_id = #{userId}
              AND status IN ('ACTIVE','DECAY')
              AND importance_score <= #{maxImportance}
              AND (
                last_access_time < #{cutoff}
                OR (last_access_time IS NULL AND create_time < #{cutoff})
              )
            ORDER BY id
            """)
    public List<Map<String, Object>> listStaleActive(@Param("userId") String userId, @Param("cutoff") Timestamp cutoff, @Param("maxImportance") double maxImportance);

    @Select("""
            <script>
            SELECT * FROM user_memory
            WHERE user_id = #{userId}
              AND status IN ('ACTIVE','DECAY')
              AND id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
              </foreach>
            </script>
            """)
    public List<Map<String, Object>> findActiveByIds(@Param("userId") String userId, @Param("ids") List<Long> ids);

    @Select("""
            <script>
            SELECT * FROM user_memory
            WHERE user_id = #{userId}
              AND status IN ('ACTIVE','DECAY')
              AND id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
              </foreach>
            </script>
            """)
    public List<Map<String, Object>> findRecallableByIds(@Param("userId") String userId, @Param("ids") List<Long> ids);

    @Select("""
            <script>
            SELECT * FROM user_memory
            WHERE user_id = #{userId}
              AND scope_type = #{scopeType}
              AND scope_id = #{scopeId}
              AND status IN ('ACTIVE','DECAY')
              AND id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">
                #{id}
              </foreach>
            </script>
            """)
    public List<Map<String, Object>> findRecallableByIdsInScope(@Param("userId") String userId,
                                                                @Param("scopeType") String scopeType,
                                                                @Param("scopeId") String scopeId,
                                                                @Param("ids") List<Long> ids);

    @Update("UPDATE user_memory SET status = 'ACTIVE', vector_id = #{vectorId}, collection_name = #{collectionName}, update_time = #{updateTime} WHERE user_id = #{userId} AND id = #{id} AND status = 'PENDING_VECTOR'")
    public int markActive(@Param("userId") String userId, @Param("id") long id, @Param("vectorId") String vectorId, @Param("collectionName") String collectionName, @Param("updateTime") Timestamp updateTime);

    @Update("UPDATE user_memory SET status = 'DELETED', update_time = #{updateTime} WHERE user_id = #{userId} AND id = #{id} AND status <> 'DELETED'")
    public int markDeleted(@Param("userId") String userId, @Param("id") long id, @Param("updateTime") Timestamp updateTime);

    @Update("UPDATE user_memory SET status = 'DELETED', update_time = #{updateTime} WHERE user_id = #{userId} AND status <> 'DELETED'")
    public int clear(@Param("userId") String userId, @Param("updateTime") Timestamp updateTime);

    @Update("""
            <script>
            UPDATE user_memory
            SET access_count = access_count + 1, last_access_time = #{lastAccessTime}, update_time = #{updateTime}
            WHERE user_id = #{userId}
              AND status IN ('ACTIVE','DECAY')
              AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">
              #{id}
            </foreach>
            </script>
            """)
    public int touch(@Param("userId") String userId, @Param("ids") List<Long> ids, @Param("lastAccessTime") Timestamp lastAccessTime, @Param("updateTime") Timestamp updateTime);

    @Update("UPDATE user_memory SET status = #{status}, replaced_by = #{replacedBy}, update_time = #{updateTime} WHERE user_id = #{userId} AND id = #{id} AND status IN ('ACTIVE','DECAY')")
    public int updateStatus(@Param("userId") String userId, @Param("id") long id, @Param("status") String status, @Param("replacedBy") Long replacedBy, @Param("updateTime") Timestamp updateTime);

    @Update("UPDATE user_memory SET status = 'EXPIRED', update_time = #{updateTime} WHERE user_id = #{userId} AND status IN ('ACTIVE','DECAY') AND expire_time IS NOT NULL AND expire_time <= #{updateTime}")
    public int markExpiredBefore(@Param("userId") String userId, @Param("updateTime") Timestamp updateTime);

    @Update("""
            UPDATE user_memory
            SET status = 'DECAY', update_time = #{updateTime}
            WHERE user_id = #{userId}
              AND status = 'ACTIVE'
              AND importance_score <= #{maxImportance}
              AND (
                last_access_time < #{cutoff}
                OR (last_access_time IS NULL AND create_time < #{cutoff})
              )
            """)
    public int decayStaleMemories(@Param("userId") String userId, @Param("cutoff") Timestamp cutoff, @Param("maxImportance") double maxImportance, @Param("updateTime") Timestamp updateTime);

    @Select("SELECT status AS name, COUNT(*) AS count FROM user_memory WHERE user_id = #{userId} GROUP BY status")
    public List<Map<String, Object>> countByStatus(@Param("userId") String userId);

    @Select("""
            SELECT l.action AS name, COUNT(*) AS count
            FROM user_memory_log l
            LEFT JOIN user_memory m ON l.memory_id = m.id
            WHERE m.user_id = #{userId}
            GROUP BY l.action
            """)
    public List<Map<String, Object>> countLogActions(@Param("userId") String userId);

    @Select("""
            SELECT l.*
            FROM user_memory_log l
            JOIN user_memory m ON l.memory_id = m.id
            WHERE l.memory_id = #{memoryId}
              AND m.user_id = #{userId}
            ORDER BY l.create_time DESC, l.id DESC
            """)
    public List<Map<String, Object>> logsByMemoryId(@Param("userId") String userId, @Param("memoryId") long memoryId);

    @Select("SELECT user_id, enable_write, enable_recall FROM user_memory_setting WHERE user_id = #{userId}")
    public List<Map<String, Object>> settings(@Param("userId") String userId);

    @Insert("""
            INSERT INTO user_memory_setting(user_id, enable_write, enable_recall, create_time, update_time)
            VALUES (#{userId}, #{enableWrite}, #{enableRecall}, #{createTime}, #{updateTime})
            ON DUPLICATE KEY UPDATE enable_write = VALUES(enable_write), enable_recall = VALUES(enable_recall), update_time = VALUES(update_time)
            """)
    public int saveSettings(@Param("userId") String userId, @Param("enableWrite") boolean enableWrite, @Param("enableRecall") boolean enableRecall, @Param("createTime") Timestamp createTime, @Param("updateTime") Timestamp updateTime);

    @Insert("INSERT INTO user_memory_log(memory_id, action, operator, before_content, after_content, create_time) VALUES (#{memoryId}, #{action}, #{operator}, #{before}, #{after}, #{createTime})")
    public int log(@Param("memoryId") long memoryId, @Param("action") String action, @Param("operator") String operator, @Param("before") String before, @Param("after") String after, @Param("createTime") Timestamp createTime);
}

class LongTermMemoryInsertRow {
    private Long id;
    private String userId;
    private String memoryType;
    private String content;
    private String summary;
    private double importanceScore;
    private double confidenceScore;
    private String scopeType;
    private String scopeId;
    private String sourceSessionId;
    private String sourceMessageId;
    private String sourceType;
    private Timestamp expireTime;
    private int version = 1;
    private String metadata;
    private Timestamp createTime;
    private Timestamp updateTime;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getMemoryType() {
        return memoryType;
    }

    public void setMemoryType(String memoryType) {
        this.memoryType = memoryType;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public double getImportanceScore() {
        return importanceScore;
    }

    public void setImportanceScore(double importanceScore) {
        this.importanceScore = importanceScore;
    }

    public double getConfidenceScore() {
        return confidenceScore;
    }

    public void setConfidenceScore(double confidenceScore) {
        this.confidenceScore = confidenceScore;
    }

    public String getScopeType() {
        return scopeType;
    }

    public void setScopeType(String scopeType) {
        this.scopeType = scopeType;
    }

    public String getScopeId() {
        return scopeId;
    }

    public void setScopeId(String scopeId) {
        this.scopeId = scopeId;
    }

    public String getSourceSessionId() {
        return sourceSessionId;
    }

    public void setSourceSessionId(String sourceSessionId) {
        this.sourceSessionId = sourceSessionId;
    }

    public String getSourceMessageId() {
        return sourceMessageId;
    }

    public void setSourceMessageId(String sourceMessageId) {
        this.sourceMessageId = sourceMessageId;
    }

    public String getSourceType() {
        return sourceType;
    }

    public void setSourceType(String sourceType) {
        this.sourceType = sourceType;
    }

    public String getMetadata() {
        return metadata;
    }

    public void setMetadata(String metadata) {
        this.metadata = metadata;
    }

    public Timestamp getExpireTime() {
        return expireTime;
    }

    public void setExpireTime(Timestamp expireTime) {
        this.expireTime = expireTime;
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public Timestamp getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Timestamp createTime) {
        this.createTime = createTime;
    }

    public Timestamp getUpdateTime() {
        return updateTime;
    }

    public void setUpdateTime(Timestamp updateTime) {
        this.updateTime = updateTime;
    }
}
