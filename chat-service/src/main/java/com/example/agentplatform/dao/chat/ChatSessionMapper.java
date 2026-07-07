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
              create_time DATETIME NOT NULL,
              update_time DATETIME NOT NULL,
              INDEX idx_chat_session_user_update(user_id, update_time),
              INDEX idx_chat_session_update(update_time)
            )
            """)
    public void createSessionTable();

    @Update("ALTER TABLE chat_session ADD COLUMN user_id VARCHAR(128)")
    public void addSessionUserIdColumn();

    @Update("""
            CREATE TABLE IF NOT EXISTS chat_message (
              id VARCHAR(64) PRIMARY KEY,
              session_id VARCHAR(64) NOT NULL,
              role VARCHAR(32) NOT NULL,
              content MEDIUMTEXT NOT NULL,
              token_count INT DEFAULT 0,
              summarized BOOLEAN DEFAULT FALSE,
              metadata JSON,
              create_time DATETIME NOT NULL,
              INDEX idx_chat_message_session(session_id, create_time)
            )
            """)
    public void createMessageTable();

    @Select("SELECT id,user_id,title,summary,create_time,update_time FROM chat_session ORDER BY update_time DESC")
    public List<Map<String, Object>> loadSessions();

    @Select("SELECT id,session_id,role,content,token_count,summarized,metadata,create_time FROM chat_message ORDER BY session_id, create_time ASC")
    public List<Map<String, Object>> loadMessages();

    @Insert("""
            INSERT INTO chat_session(id,user_id,title,summary,create_time,update_time)
            VALUES(#{id},#{userId},#{title},#{summary},#{createTime},#{updateTime})
            ON DUPLICATE KEY UPDATE user_id=VALUES(user_id), title=VALUES(title), summary=VALUES(summary), update_time=VALUES(update_time)
            """)
    public int upsertSession(@Param("id") String id, @Param("userId") String userId, @Param("title") String title, @Param("summary") String summary, @Param("createTime") Timestamp createTime, @Param("updateTime") Timestamp updateTime);

    @Delete("DELETE FROM chat_message WHERE session_id=#{sessionId}")
    public int deleteMessages(@Param("sessionId") String sessionId);

    @Insert("""
            <script>
            INSERT INTO chat_message(id,session_id,role,content,token_count,summarized,metadata,create_time) VALUES
            <foreach collection="messages" item="message" separator=",">
              (#{message.id}, #{sessionId}, #{message.role}, #{message.content}, #{message.tokenCount}, #{message.summarized}, #{message.metadataJson}, #{message.createTime})
            </foreach>
            </script>
            """)
    public int insertMessages(@Param("sessionId") String sessionId, @Param("messages") List<ChatMessageRow> messages);
}

record ChatMessageRow(String id, String role, String content, int tokenCount, boolean summarized, String metadataJson, Timestamp createTime) {
}
