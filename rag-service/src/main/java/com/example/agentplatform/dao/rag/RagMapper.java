package com.example.agentplatform.dao.rag;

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
    @Select("SELECT GET_LOCK('rag_schema_v2', 30)")
    public Integer acquireSchemaLock();

    @Select("SELECT RELEASE_LOCK('rag_schema_v2')")
    public Integer releaseSchemaLock();

    @Update("CREATE TABLE IF NOT EXISTS rag_document (document_id VARCHAR(64) PRIMARY KEY, name VARCHAR(255) NOT NULL, content_type VARCHAR(128), chunk_count INT DEFAULT 0, owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user', visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE', create_time DATETIME NOT NULL, INDEX idx_rag_doc_owner(owner_user_id, create_time))")
    public void createDocumentTable();

    @Update("CREATE TABLE IF NOT EXISTS knowledge_chunk (id VARCHAR(64) PRIMARY KEY, kb_id VARCHAR(64) NOT NULL, doc_id VARCHAR(64) NOT NULL, chunk_index INT NOT NULL, title VARCHAR(255), section VARCHAR(255), page INT DEFAULT 0, content MEDIUMTEXT NOT NULL, summary TEXT, metadata JSON, vector_id VARCHAR(128), sparse_vector_id VARCHAR(128), token_count INT DEFAULT 0, source VARCHAR(512), tags JSON, owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user', visibility VARCHAR(32) NOT NULL DEFAULT 'PRIVATE', create_time DATETIME, INDEX idx_doc_id(doc_id), INDEX idx_kb_id(kb_id), INDEX idx_chunk_owner(owner_user_id, kb_id))")
    public void createChunkTable();

    @Update("CREATE TABLE IF NOT EXISTS rag_eval_dataset (id VARCHAR(64) PRIMARY KEY, kb_id VARCHAR(64) NOT NULL, name VARCHAR(255), description TEXT, owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user', create_time DATETIME, INDEX idx_eval_dataset_owner(owner_user_id, create_time))")
    public void createEvalDatasetTable();

    @Update("CREATE TABLE IF NOT EXISTS rag_eval_question (id VARCHAR(64) PRIMARY KEY, dataset_id VARCHAR(64) NOT NULL, question TEXT NOT NULL, expected_doc_id VARCHAR(64), expected_chunk_ids JSON, answer_keywords JSON, expected_answer TEXT, category VARCHAR(128), create_time DATETIME, INDEX idx_dataset_id(dataset_id))")
    public void createEvalQuestionTable();

    @Update("CREATE TABLE IF NOT EXISTS rag_eval_run (id VARCHAR(64) PRIMARY KEY, dataset_id VARCHAR(64) NOT NULL, kb_id VARCHAR(64) NOT NULL, name VARCHAR(255), status VARCHAR(32) NOT NULL, config JSON, metrics JSON, owner_user_id VARCHAR(128) NOT NULL DEFAULT 'legacy-user', create_time DATETIME, start_time DATETIME, end_time DATETIME, INDEX idx_dataset_id(dataset_id), INDEX idx_eval_run_owner(owner_user_id, create_time))")
    public void createEvalRunTable();

    @Update("CREATE TABLE IF NOT EXISTS rag_eval_run_item (id VARCHAR(64) PRIMARY KEY, run_id VARCHAR(64) NOT NULL, question TEXT NOT NULL, expected_answer TEXT, answer_text MEDIUMTEXT, returned_chunk_ids JSON, hit BOOLEAN, first_rank INT, context_precision DOUBLE, context_recall DOUBLE, answer_relevancy DOUBLE, faithfulness DOUBLE, hallucinated BOOLEAN, refused BOOLEAN, error_message TEXT, create_time DATETIME, INDEX idx_run_id(run_id))")
    public void createEvalRunItemTable();

    @Update("ALTER TABLE rag_document ADD COLUMN ${column} ${definition}")
    public void addDocumentColumnIfMissing(@Param("column") String column, @Param("definition") String definition);

    @Update("ALTER TABLE knowledge_chunk ADD COLUMN ${column} ${definition}")
    public void addChunkColumnIfMissing(@Param("column") String column, @Param("definition") String definition);

    @Update("ALTER TABLE rag_document MODIFY COLUMN active_generation_id VARCHAR(128) NOT NULL DEFAULT ''")
    void widenDocumentGenerationId();

    @Update("ALTER TABLE knowledge_chunk MODIFY COLUMN generation_id VARCHAR(128) NOT NULL DEFAULT 'legacy'")
    void widenChunkGenerationId();

    @Update("ALTER TABLE rag_eval_dataset ADD COLUMN ${column} ${definition}")
    public void addEvalDatasetColumnIfMissing(@Param("column") String column, @Param("definition") String definition);

    @Update("ALTER TABLE rag_eval_run ADD COLUMN ${column} ${definition}")
    public void addEvalRunColumnIfMissing(@Param("column") String column, @Param("definition") String definition);

    @Update("ALTER TABLE rag_eval_question ADD COLUMN ${column} ${definition}")
    public void addEvalQuestionColumnIfMissing(@Param("column") String column, @Param("definition") String definition);

    @Select("SELECT document_id,name,content_type,chunk_count,owner_user_id,visibility,status,last_job_id,version,object_key,active_generation_id,create_time,updated_time FROM rag_document ORDER BY create_time DESC")
    public List<Map<String, Object>> loadDocuments();

    @Delete("DELETE FROM rag_document")
    public void deleteDocuments();

    @Insert("""
            <script>
            INSERT INTO rag_document(document_id,name,content_type,chunk_count,owner_user_id,visibility,create_time) VALUES
            <foreach collection="documents" item="document" separator=",">
              (#{document.documentId}, #{document.name}, #{document.contentType}, #{document.chunkCount}, #{document.ownerUserId}, #{document.visibility}, #{document.createTime})
            </foreach>
            </script>
            """)
    public void insertDocuments(@Param("documents") List<RagDocumentRow> documents);

    @Select("""
            SELECT COALESCE(NULLIF(c.logical_chunk_id,''),c.id) id,c.kb_id,c.doc_id,c.chunk_index,
              c.title,c.section,c.page,c.page_end,c.content,c.retrieval_text,c.metadata,c.vector_id,
              c.sparse_vector_id,c.token_count,c.source,c.tags,c.owner_user_id,c.visibility,c.generation_id,
              c.chunk_level,c.parent_chunk_id,c.source_anchor,c.parser_version,c.chunker_version,
              c.block_start,c.block_end
            FROM knowledge_chunk c JOIN rag_document d
              ON c.doc_id=d.document_id AND c.generation_id=d.active_generation_id
            ORDER BY c.doc_id,c.chunk_level DESC,c.chunk_index
            """)
    public List<Map<String, Object>> loadChunks();

    @Delete("DELETE FROM knowledge_chunk")
    public void deleteChunks();

    @Insert("""
            <script>
            INSERT INTO knowledge_chunk(id,kb_id,doc_id,chunk_index,title,section,page,content,summary,metadata,vector_id,sparse_vector_id,token_count,source,tags,owner_user_id,visibility,create_time) VALUES
            <foreach collection="chunks" item="chunk" separator=",">
              (#{chunk.id}, #{chunk.kbId}, #{chunk.docId}, #{chunk.chunkIndex}, #{chunk.title}, #{chunk.section}, #{chunk.page}, #{chunk.content}, #{chunk.summary}, #{chunk.metadataJson}, #{chunk.vectorId}, #{chunk.sparseVectorId}, #{chunk.tokenCount}, #{chunk.source}, #{chunk.tagsJson}, #{chunk.ownerUserId}, #{chunk.visibility}, #{chunk.createTime})
            </foreach>
            </script>
            """)
    public void insertChunks(@Param("chunks") List<RagChunkRow> chunks);

    @Insert("INSERT INTO rag_eval_dataset(id,kb_id,name,description,owner_user_id,create_time) VALUES(#{id},#{kbId},#{name},#{description},#{ownerUserId},#{createTime})")
    public void insertDataset(RagEvalDatasetRow dataset);

    @Insert("""
            <script>
            INSERT INTO rag_eval_question(id,dataset_id,question,expected_doc_id,expected_chunk_ids,answer_keywords,expected_answer,category,create_time) VALUES
            <foreach collection="questions" item="question" separator=",">
              (#{question.id}, #{question.datasetId}, #{question.question}, #{question.expectedDocId}, #{question.expectedChunkIdsJson}, #{question.answerKeywordsJson}, #{question.expectedAnswer}, #{question.category}, #{question.createTime})
            </foreach>
            </script>
            """)
    public void insertQuestions(@Param("questions") List<RagEvalQuestionRow> questions);

    @Insert("INSERT INTO rag_eval_question(id,dataset_id,question,expected_doc_id,expected_chunk_ids,answer_keywords,expected_answer,category,create_time) VALUES(#{id},#{datasetId},#{question},#{expectedDocId},#{expectedChunkIdsJson},#{answerKeywordsJson},#{expectedAnswer},#{category},#{createTime})")
    public void insertQuestion(RagEvalQuestionRow question);

    @Select("SELECT d.id,d.kb_id,d.name,d.description,d.owner_user_id,d.create_time,COUNT(q.id) question_count FROM rag_eval_dataset d LEFT JOIN rag_eval_question q ON d.id=q.dataset_id GROUP BY d.id,d.kb_id,d.name,d.description,d.owner_user_id,d.create_time ORDER BY d.create_time DESC")
    public List<Map<String, Object>> datasets();

    @Select("SELECT COUNT(*) FROM rag_eval_dataset WHERE id=#{datasetId} AND owner_user_id=#{ownerUserId}")
    public int datasetCount(@Param("datasetId") String datasetId, @Param("ownerUserId") String ownerUserId);

    @Select("SELECT id,question,expected_chunk_ids,answer_keywords,expected_answer,category FROM rag_eval_question WHERE dataset_id=#{datasetId} ORDER BY create_time ASC")
    public List<Map<String, Object>> questions(@Param("datasetId") String datasetId);

    @Update("UPDATE rag_eval_question SET question=#{question}, expected_chunk_ids=#{expectedChunkIdsJson}, answer_keywords=#{answerKeywordsJson}, expected_answer=#{expectedAnswer}, category=#{category} WHERE dataset_id=#{datasetId} AND id=#{questionId}")
    public int updateQuestion(@Param("datasetId") String datasetId,
                              @Param("questionId") String questionId,
                              @Param("question") String question,
                              @Param("expectedChunkIdsJson") String expectedChunkIdsJson,
                              @Param("answerKeywordsJson") String answerKeywordsJson,
                              @Param("expectedAnswer") String expectedAnswer,
                              @Param("category") String category);

    @Delete("DELETE FROM rag_eval_question WHERE dataset_id=#{datasetId} AND id=#{questionId}")
    public int deleteQuestion(@Param("datasetId") String datasetId, @Param("questionId") String questionId);

    @Insert("INSERT INTO rag_eval_run(id,dataset_id,kb_id,name,status,config,metrics,owner_user_id,create_time,start_time,end_time) VALUES(#{id},#{datasetId},#{kbId},#{name},#{status},#{configJson},#{metricsJson},#{ownerUserId},#{createTime},#{startTime},#{endTime})")
    public void insertRun(RagEvalRunRow run);

    @Insert("""
            <script>
            INSERT INTO rag_eval_run_item(id,run_id,question,expected_answer,answer_text,returned_chunk_ids,hit,first_rank,context_precision,context_recall,answer_relevancy,faithfulness,hallucinated,refused,error_message,create_time) VALUES
            <foreach collection="items" item="item" separator=",">
              (#{item.id}, #{item.runId}, #{item.question}, #{item.expectedAnswer}, #{item.answer}, #{item.returnedChunkIdsJson}, #{item.hit}, #{item.firstRank}, #{item.contextPrecision}, #{item.contextRecall}, #{item.answerRelevancy}, #{item.faithfulness}, #{item.hallucinated}, #{item.refused}, #{item.errorMessage}, #{item.createTime})
            </foreach>
            </script>
            """)
    public void insertRunItems(@Param("items") List<RagEvalRunItemRow> items);

    @Update("UPDATE rag_eval_run SET status=#{status}, metrics=#{metricsJson}, end_time=#{endTime} WHERE id=#{id}")
    public void updateRunResult(@Param("id") String id, @Param("status") String status, @Param("metricsJson") String metricsJson, @Param("endTime") Timestamp endTime);

    @Update("UPDATE rag_eval_run SET status='FAILED', metrics=#{metricsJson}, end_time=#{endTime} WHERE id=#{id}")
    public void failRun(@Param("id") String id, @Param("metricsJson") String metricsJson, @Param("endTime") Timestamp endTime);

    @Select("SELECT id,dataset_id,kb_id,name,status,metrics,owner_user_id,create_time,start_time,end_time FROM rag_eval_run ORDER BY create_time DESC")
    public List<Map<String, Object>> runs();

    @Select("SELECT id,dataset_id,kb_id,name,status,metrics,owner_user_id,create_time,start_time,end_time FROM rag_eval_run WHERE id=#{runId}")
    public Map<String, Object> run(@Param("runId") String runId);

    @Select("SELECT id,run_id,question,expected_answer,answer_text,returned_chunk_ids,hit,first_rank,context_precision,context_recall,answer_relevancy,faithfulness,hallucinated,refused,error_message FROM rag_eval_run_item WHERE run_id=#{runId} ORDER BY create_time ASC")
    public List<Map<String, Object>> runItems(@Param("runId") String runId);
}

record RagDocumentRow(String documentId, String name, String contentType, int chunkCount, String ownerUserId, String visibility, Timestamp createTime) {
}

record RagChunkRow(String id, String kbId, String docId, int chunkIndex, String title, String section, int page, String content, String summary, String metadataJson, String vectorId, String sparseVectorId, int tokenCount, String source, String tagsJson, String ownerUserId, String visibility, Timestamp createTime) {
}

record RagEvalDatasetRow(String id, String kbId, String name, String description, String ownerUserId, Timestamp createTime) {
}

record RagEvalQuestionRow(String id, String datasetId, String question, String expectedDocId, String expectedChunkIdsJson, String answerKeywordsJson, String expectedAnswer, String category, Timestamp createTime) {
}

record RagEvalRunRow(String id, String datasetId, String kbId, String name, String status, String configJson, String metricsJson, String ownerUserId, Timestamp createTime, Timestamp startTime, Timestamp endTime) {
}

record RagEvalRunItemRow(String id, String runId, String question, String expectedAnswer, String answer, String returnedChunkIdsJson, boolean hit, int firstRank, double contextPrecision, double contextRecall, double answerRelevancy, double faithfulness, boolean hallucinated, boolean refused, String errorMessage, Timestamp createTime) {
}
