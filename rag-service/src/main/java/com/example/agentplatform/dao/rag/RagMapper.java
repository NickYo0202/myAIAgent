package com.example.agentplatform.dao.rag;

import com.example.agentplatform.domain.rag.Vector;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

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
public interface RagMapper {
    @Update("CREATE TABLE IF NOT EXISTS rag_document (document_id VARCHAR(64) PRIMARY KEY, name VARCHAR(255) NOT NULL, content_type VARCHAR(128), chunk_count INT DEFAULT 0, create_time DATETIME NOT NULL)")
    public void createDocumentTable();

    @Update("CREATE TABLE IF NOT EXISTS knowledge_chunk (id VARCHAR(64) PRIMARY KEY, kb_id VARCHAR(64) NOT NULL, doc_id VARCHAR(64) NOT NULL, chunk_index INT NOT NULL, title VARCHAR(255), section VARCHAR(255), page INT DEFAULT 0, content MEDIUMTEXT NOT NULL, summary TEXT, metadata JSON, vector_id VARCHAR(128), sparse_vector_id VARCHAR(128), token_count INT DEFAULT 0, source VARCHAR(512), tags JSON, create_time DATETIME, INDEX idx_doc_id(doc_id), INDEX idx_kb_id(kb_id))")
    public void createChunkTable();

    @Update("CREATE TABLE IF NOT EXISTS rag_eval_dataset (id VARCHAR(64) PRIMARY KEY, kb_id VARCHAR(64) NOT NULL, name VARCHAR(255), description TEXT, create_time DATETIME)")
    public void createEvalDatasetTable();

    @Update("CREATE TABLE IF NOT EXISTS rag_eval_question (id VARCHAR(64) PRIMARY KEY, dataset_id VARCHAR(64) NOT NULL, question TEXT NOT NULL, expected_doc_id VARCHAR(64), expected_chunk_ids JSON, answer_keywords JSON, create_time DATETIME, INDEX idx_dataset_id(dataset_id))")
    public void createEvalQuestionTable();

    @Update("ALTER TABLE knowledge_chunk ADD COLUMN ${column} ${definition}")
    public void addChunkColumnIfMissing(@Param("column") String column, @Param("definition") String definition);

    @Select("SELECT document_id,name,content_type,chunk_count,create_time FROM rag_document ORDER BY create_time DESC")
    public List<Map<String, Object>> loadDocuments();

    @Delete("DELETE FROM rag_document")
    public void deleteDocuments();

    @Insert("""
            <script>
            INSERT INTO rag_document(document_id,name,content_type,chunk_count,create_time) VALUES
            <foreach collection="documents" item="document" separator=",">
              (#{document.documentId}, #{document.name}, #{document.contentType}, #{document.chunkCount}, #{document.createTime})
            </foreach>
            </script>
            """)
    public void insertDocuments(@Param("documents") List<RagDocumentRow> documents);

    @Select("SELECT id,kb_id,doc_id,chunk_index,title,section,page,content,metadata,vector_id,sparse_vector_id,token_count,source,tags FROM knowledge_chunk ORDER BY doc_id,chunk_index")
    public List<Map<String, Object>> loadChunks();

    @Delete("DELETE FROM knowledge_chunk")
    public void deleteChunks();

    @Insert("""
            <script>
            INSERT INTO knowledge_chunk(id,kb_id,doc_id,chunk_index,title,section,page,content,summary,metadata,vector_id,sparse_vector_id,token_count,source,tags,create_time) VALUES
            <foreach collection="chunks" item="chunk" separator=",">
              (#{chunk.id}, #{chunk.kbId}, #{chunk.docId}, #{chunk.chunkIndex}, #{chunk.title}, #{chunk.section}, #{chunk.page}, #{chunk.content}, #{chunk.summary}, #{chunk.metadataJson}, #{chunk.vectorId}, #{chunk.sparseVectorId}, #{chunk.tokenCount}, #{chunk.source}, #{chunk.tagsJson}, #{chunk.createTime})
            </foreach>
            </script>
            """)
    public void insertChunks(@Param("chunks") List<RagChunkRow> chunks);

    @Insert("INSERT INTO rag_eval_dataset(id,kb_id,name,description,create_time) VALUES(#{id},#{kbId},#{name},#{description},#{createTime})")
    public void insertDataset(RagEvalDatasetRow dataset);

    @Insert("""
            <script>
            INSERT INTO rag_eval_question(id,dataset_id,question,expected_doc_id,expected_chunk_ids,answer_keywords,create_time) VALUES
            <foreach collection="questions" item="question" separator=",">
              (#{question.id}, #{question.datasetId}, #{question.question}, #{question.expectedDocId}, #{question.expectedChunkIdsJson}, #{question.answerKeywordsJson}, #{question.createTime})
            </foreach>
            </script>
            """)
    public void insertQuestions(@Param("questions") List<RagEvalQuestionRow> questions);

    @Select("SELECT d.id,d.kb_id,d.name,d.description,d.create_time,COUNT(q.id) question_count FROM rag_eval_dataset d LEFT JOIN rag_eval_question q ON d.id=q.dataset_id GROUP BY d.id,d.kb_id,d.name,d.description,d.create_time ORDER BY d.create_time DESC")
    public List<Map<String, Object>> datasets();

    @Select("SELECT question,expected_chunk_ids,answer_keywords FROM rag_eval_question WHERE dataset_id=#{datasetId} ORDER BY create_time ASC")
    public List<Map<String, Object>> questions(@Param("datasetId") String datasetId);
}

record RagDocumentRow(String documentId, String name, String contentType, int chunkCount, Timestamp createTime) {
}

record RagChunkRow(String id, String kbId, String docId, int chunkIndex, String title, String section, int page, String content, String summary, String metadataJson, String vectorId, String sparseVectorId, int tokenCount, String source, String tagsJson, Timestamp createTime) {
}

record RagEvalDatasetRow(String id, String kbId, String name, String description, Timestamp createTime) {
}

record RagEvalQuestionRow(String id, String datasetId, String question, String expectedDocId, String expectedChunkIdsJson, String answerKeywordsJson, Timestamp createTime) {
}
