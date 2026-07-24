package com.example.agentplatform.dao.rag;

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
public interface RagIngestionMapper {
    @Update("""
            CREATE TABLE IF NOT EXISTS rag_document_generation (
              generation_id VARCHAR(128) PRIMARY KEY,
              document_id VARCHAR(64) NOT NULL,
              kb_id VARCHAR(64) NOT NULL,
              owner_user_id VARCHAR(128) NOT NULL,
              status VARCHAR(32) NOT NULL,
              parser_version VARCHAR(64),
              chunker_version VARCHAR(64),
              chunk_count INT DEFAULT 0,
              error_message TEXT,
              vector_migrated_at DATETIME,
              created_at DATETIME NOT NULL,
              published_at DATETIME,
              retired_at DATETIME,
              INDEX idx_generation_document(document_id, status),
              INDEX idx_generation_cleanup(status, retired_at)
            )
            """)
    void createGenerationTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS rag_ingest_job (
              job_id VARCHAR(64) PRIMARY KEY,
              document_id VARCHAR(64) NOT NULL,
              generation_id VARCHAR(128) NOT NULL,
              kb_id VARCHAR(64) NOT NULL,
              owner_user_id VARCHAR(128) NOT NULL,
              status VARCHAR(32) NOT NULL,
              stage VARCHAR(32),
              attempt INT NOT NULL DEFAULT 0,
              max_attempts INT NOT NULL DEFAULT 4,
              worker_id VARCHAR(128),
              error_message TEXT,
              retry_at DATETIME NOT NULL,
              heartbeat_at DATETIME,
              created_at DATETIME NOT NULL,
              updated_at DATETIME NOT NULL,
              started_at DATETIME,
              completed_at DATETIME,
              INDEX idx_ingest_queue(status, retry_at),
              INDEX idx_ingest_owner(owner_user_id, created_at),
              INDEX idx_ingest_heartbeat(status, heartbeat_at)
            )
            """)
    void createJobTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS rag_kb_version (
              owner_user_id VARCHAR(128) NOT NULL,
              kb_id VARCHAR(64) NOT NULL,
              version BIGINT NOT NULL DEFAULT 0,
              updated_at DATETIME NOT NULL,
              PRIMARY KEY(owner_user_id, kb_id)
            )
            """)
    void createKbVersionTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS rag_vector_delete_tombstone (
              document_id VARCHAR(64) PRIMARY KEY,
              owner_user_id VARCHAR(128) NOT NULL,
              created_at DATETIME NOT NULL,
              updated_at DATETIME NOT NULL,
              INDEX idx_vector_delete_updated(updated_at)
            )
            """)
    void createVectorDeleteTombstoneTable();

    @Update("""
            CREATE TABLE IF NOT EXISTS rag_generation_cleanup_tombstone (
              generation_id VARCHAR(128) PRIMARY KEY,
              job_id VARCHAR(64) NOT NULL,
              attempt INT NOT NULL,
              revision BIGINT NOT NULL DEFAULT 1,
              created_at DATETIME NOT NULL,
              updated_at DATETIME NOT NULL,
              INDEX idx_generation_cleanup_updated(updated_at)
            )
            """)
    void createGenerationCleanupTombstoneTable();

    @Update("""
            ALTER TABLE rag_generation_cleanup_tombstone
            ADD COLUMN revision BIGINT NOT NULL DEFAULT 1
            """)
    void addGenerationCleanupRevisionColumn();

    @Update("ALTER TABLE rag_document_generation ADD COLUMN vector_migrated_at DATETIME NULL")
    void addGenerationMigrationColumn();

    @Update("ALTER TABLE knowledge_chunk MODIFY COLUMN id VARCHAR(64) NOT NULL")
    void normalizeChunkIdColumn();

    @Update("""
            INSERT IGNORE INTO rag_document_generation(
              generation_id,document_id,kb_id,owner_user_id,status,parser_version,chunker_version,
              chunk_count,created_at,published_at
            )
            SELECT CONCAT('legacy-',doc_id),doc_id,COALESCE(NULLIF(kb_id,''),'default'),
                   owner_user_id,'ACTIVE','legacy','legacy',COUNT(*),COALESCE(MIN(create_time),NOW()),NOW()
            FROM knowledge_chunk GROUP BY doc_id,kb_id,owner_user_id
            """)
    void backfillLegacyGenerations();

    @Update("""
            UPDATE knowledge_chunk
            SET generation_id=CONCAT('legacy-',doc_id),
                logical_chunk_id=COALESCE(NULLIF(logical_chunk_id,''),id),
                chunk_level=COALESCE(NULLIF(chunk_level,''),'CHILD'),
                page_end=GREATEST(COALESCE(page_end,0),COALESCE(page,0)),
                retrieval_text=COALESCE(NULLIF(retrieval_text,''),content),
                parser_version=COALESCE(NULLIF(parser_version,''),'legacy'),
                chunker_version=COALESCE(NULLIF(chunker_version,''),'legacy')
            WHERE generation_id IS NULL OR generation_id='' OR generation_id='legacy'
            """)
    void backfillLegacyChunks();

    @Update("""
            UPDATE rag_document
            SET kb_id=COALESCE(NULLIF(kb_id,''),'default'),
                status=CASE WHEN status IS NULL OR status='' THEN 'READY' ELSE status END,
                active_generation_id=CASE
                  WHEN active_generation_id IS NULL OR active_generation_id='' THEN CONCAT('legacy-',document_id)
                  ELSE active_generation_id END,
                updated_time=COALESCE(updated_time,create_time),
                version=CASE WHEN version IS NULL OR version=0 THEN 1 ELSE version END
            """)
    void backfillLegacyDocuments();

    @Update("""
            INSERT INTO rag_kb_version(owner_user_id,kb_id,version,updated_at)
            SELECT owner_user_id,COALESCE(NULLIF(kb_id,''),'default'),MAX(version),NOW()
            FROM rag_document GROUP BY owner_user_id,kb_id
            ON DUPLICATE KEY UPDATE version=GREATEST(version,VALUES(version)),updated_at=VALUES(updated_at)
            """)
    void backfillKbVersions();

    @Insert("""
            INSERT INTO rag_document(
              document_id,kb_id,name,content_type,chunk_count,owner_user_id,visibility,object_key,sha256,
              status,active_generation_id,version,last_job_id,create_time,updated_time
            ) VALUES(
              #{documentId},#{kbId},#{name},#{contentType},0,#{ownerUserId},#{visibility},#{objectKey},
              #{sha256},#{status},'',0,#{lastJobId},#{createTime},#{updatedAt}
            )
            """)
    void insertDocument(RagIngestDocumentRow document);

    @Update("""
            UPDATE rag_document SET status='QUEUED',last_job_id=#{jobId},updated_time=#{now}
            WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}
            """)
    int markDocumentQueued(@Param("ownerUserId") String ownerUserId,
                           @Param("documentId") String documentId,
                           @Param("jobId") String jobId,
                           @Param("now") Timestamp now);

    @Insert("""
            INSERT INTO rag_ingest_job(
              job_id,document_id,generation_id,kb_id,owner_user_id,status,stage,attempt,max_attempts,
              worker_id,error_message,retry_at,heartbeat_at,created_at,updated_at,started_at,completed_at
            ) VALUES(
              #{jobId},#{documentId},#{generationId},#{kbId},#{ownerUserId},#{status},#{stage},#{attempt},
              #{maxAttempts},#{workerId},#{errorMessage},#{retryAt},#{heartbeatAt},#{createdAt},#{updatedAt},
              #{startedAt},#{completedAt}
            )
            """)
    void insertJob(RagIngestJobRow job);

    @Select("""
            SELECT document_id,kb_id,name,content_type,object_key,sha256,status,active_generation_id,
                   version,chunk_count,owner_user_id,visibility,last_job_id,create_time,updated_time
            FROM rag_document WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}
            """)
    Map<String, Object> document(@Param("ownerUserId") String ownerUserId,
                                 @Param("documentId") String documentId);

    @Select("""
            SELECT document_id,kb_id,name,content_type,object_key,sha256,status,active_generation_id,
                   version,chunk_count,owner_user_id,visibility,last_job_id,create_time,updated_time
            FROM rag_document
            WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}
            FOR UPDATE
            """)
    Map<String, Object> lockDocument(@Param("ownerUserId") String ownerUserId,
                                     @Param("documentId") String documentId);

    @Select("""
            SELECT document_id,kb_id,name,content_type,object_key,sha256,status,active_generation_id,
                   version,chunk_count,owner_user_id,visibility,last_job_id,create_time,updated_time
            FROM rag_document WHERE owner_user_id=#{ownerUserId}
            ORDER BY COALESCE(updated_time,create_time) DESC
            """)
    List<Map<String, Object>> documents(@Param("ownerUserId") String ownerUserId);

    @Select("""
            SELECT job_id,document_id,generation_id,kb_id,owner_user_id,status,stage,attempt,max_attempts,
                   worker_id,error_message,retry_at,heartbeat_at,created_at,updated_at,started_at,completed_at
            FROM rag_ingest_job WHERE job_id=#{jobId}
            """)
    Map<String, Object> job(@Param("jobId") String jobId);

    @Update("""
            UPDATE rag_ingest_job
            SET status='RUNNING',stage='PARSING',attempt=attempt+1,worker_id=#{workerId},
                error_message='',heartbeat_at=#{now},updated_at=#{now},started_at=COALESCE(started_at,#{now})
            WHERE job_id=#{jobId} AND status='QUEUED' AND retry_at<=#{now}
            """)
    int claim(@Param("jobId") String jobId, @Param("workerId") String workerId, @Param("now") Timestamp now);

    @Update("UPDATE rag_document d JOIN rag_ingest_job j ON d.document_id=j.document_id SET d.status='PROCESSING',d.updated_time=#{now} WHERE j.job_id=#{jobId}")
    void markDocumentProcessing(@Param("jobId") String jobId, @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_ingest_job SET stage=#{stage},updated_at=#{now}
            WHERE job_id=#{jobId} AND status='RUNNING' AND worker_id=#{workerId} AND attempt=#{attempt}
            """)
    int updateStage(@Param("jobId") String jobId,
                    @Param("workerId") String workerId,
                    @Param("attempt") int attempt,
                    @Param("stage") String stage,
                    @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_ingest_job SET heartbeat_at=#{now},updated_at=#{now}
            WHERE job_id=#{jobId} AND status='RUNNING' AND worker_id=#{workerId} AND attempt=#{attempt}
            """)
    int heartbeat(@Param("jobId") String jobId,
                  @Param("workerId") String workerId,
                  @Param("attempt") int attempt,
                  @Param("now") Timestamp now);

    @Select("""
            SELECT job_id FROM rag_ingest_job
            WHERE job_id=#{jobId} AND status='RUNNING' AND worker_id=#{workerId} AND attempt=#{attempt}
            FOR UPDATE
            """)
    String lockLease(@Param("jobId") String jobId,
                     @Param("workerId") String workerId,
                     @Param("attempt") int attempt);

    @Insert("""
            INSERT INTO rag_document_generation(
              generation_id,document_id,kb_id,owner_user_id,status,parser_version,chunker_version,
              chunk_count,error_message,created_at
            )
            SELECT generation_id,document_id,kb_id,owner_user_id,'BUILDING',#{parserVersion},#{chunkerVersion},
                   #{chunkCount},'',#{now}
            FROM rag_ingest_job WHERE job_id=#{jobId}
            ON DUPLICATE KEY UPDATE status='BUILDING',parser_version=VALUES(parser_version),
              chunker_version=VALUES(chunker_version),chunk_count=VALUES(chunk_count),error_message=''
            """)
    void upsertBuildingGeneration(@Param("jobId") String jobId,
                                  @Param("parserVersion") String parserVersion,
                                  @Param("chunkerVersion") String chunkerVersion,
                                  @Param("chunkCount") int chunkCount,
                                  @Param("now") Timestamp now);

    @Delete("DELETE FROM knowledge_chunk WHERE generation_id=#{generationId}")
    void deleteGenerationChunks(@Param("generationId") String generationId);

    @Insert("""
            <script>
            INSERT INTO knowledge_chunk(
              id,logical_chunk_id,kb_id,doc_id,generation_id,chunk_level,parent_chunk_id,chunk_index,title,
              section,page,page_end,block_start,block_end,source_anchor,content,retrieval_text,summary,metadata,
              vector_id,sparse_vector_id,token_count,source,tags,parser_version,chunker_version,
              owner_user_id,visibility,create_time
            ) VALUES
            <foreach collection="chunks" item="chunk" separator=",">
              (#{chunk.storageId},#{chunk.logicalChunkId},#{chunk.kbId},#{chunk.docId},#{chunk.generationId},
               #{chunk.chunkLevel},#{chunk.parentChunkId},#{chunk.chunkIndex},#{chunk.title},#{chunk.section},
               #{chunk.page},#{chunk.pageEnd},#{chunk.blockStart},#{chunk.blockEnd},#{chunk.sourceAnchor},
               #{chunk.content},#{chunk.retrievalText},'',#{chunk.metadataJson},#{chunk.vectorId},'',
               #{chunk.tokenCount},#{chunk.source},#{chunk.tagsJson},#{chunk.parserVersion},
               #{chunk.chunkerVersion},#{chunk.ownerUserId},#{chunk.visibility},#{chunk.createTime})
            </foreach>
            </script>
            """)
    void insertGenerationChunks(@Param("chunks") List<RagIngestChunkRow> chunks);

    @Update("UPDATE rag_document_generation SET status='RETIRED',retired_at=#{now} WHERE document_id=#{documentId} AND status='ACTIVE' AND generation_id<>#{generationId}")
    void retireActiveGenerations(@Param("documentId") String documentId,
                                 @Param("generationId") String generationId,
                                 @Param("now") Timestamp now);

    @Update("UPDATE rag_document_generation SET status='ACTIVE',published_at=#{now},retired_at=NULL WHERE generation_id=#{generationId} AND status='BUILDING'")
    int activateGeneration(@Param("generationId") String generationId, @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_document d JOIN rag_ingest_job j ON d.document_id=j.document_id
            SET d.active_generation_id=#{generationId},d.status='READY',d.chunk_count=#{chunkCount},
                d.version=d.version+1,d.last_job_id=j.job_id,d.updated_time=#{now}
            WHERE j.job_id=#{jobId}
            """)
    int activateDocument(@Param("jobId") String jobId,
                         @Param("generationId") String generationId,
                         @Param("chunkCount") int chunkCount,
                         @Param("now") Timestamp now);

    @Insert("""
            INSERT INTO rag_kb_version(owner_user_id,kb_id,version,updated_at)
            SELECT owner_user_id,kb_id,1,#{now} FROM rag_ingest_job WHERE job_id=#{jobId}
            ON DUPLICATE KEY UPDATE version=version+1,updated_at=VALUES(updated_at)
            """)
    void incrementKbVersion(@Param("jobId") String jobId, @Param("now") Timestamp now);

    @Update("UPDATE rag_ingest_job SET status='SUCCEEDED',stage='PUBLISHING',error_message='',heartbeat_at=#{now},updated_at=#{now},completed_at=#{now} WHERE job_id=#{jobId} AND status='RUNNING'")
    int completeJob(@Param("jobId") String jobId, @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_ingest_job SET status='QUEUED',worker_id='',error_message=#{errorMessage},
              retry_at=#{retryAt},heartbeat_at=NULL,updated_at=#{now}
            WHERE job_id=#{jobId} AND status='RUNNING' AND worker_id=#{workerId} AND attempt=#{attempt}
            """)
    int scheduleRetry(@Param("jobId") String jobId,
                      @Param("workerId") String workerId,
                      @Param("attempt") int attempt,
                      @Param("errorMessage") String errorMessage,
                      @Param("retryAt") Timestamp retryAt,
                      @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_ingest_job SET status='FAILED',error_message=#{errorMessage},updated_at=#{now},
              completed_at=#{now}
            WHERE job_id=#{jobId} AND status='RUNNING' AND worker_id=#{workerId} AND attempt=#{attempt}
            """)
    int failJob(@Param("jobId") String jobId,
                @Param("workerId") String workerId,
                @Param("attempt") int attempt,
                @Param("errorMessage") String errorMessage,
                @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_document_generation g JOIN rag_ingest_job j ON g.generation_id=j.generation_id
            SET g.status='FAILED',g.error_message=#{errorMessage}
            WHERE j.job_id=#{jobId} AND g.status='BUILDING'
            """)
    void failGeneration(@Param("jobId") String jobId, @Param("errorMessage") String errorMessage);

    @Update("""
            UPDATE rag_document d JOIN rag_ingest_job j ON d.document_id=j.document_id
            SET d.status=CASE WHEN d.active_generation_id IS NULL OR d.active_generation_id='' THEN #{status} ELSE 'READY' END,
                d.updated_time=#{now}
            WHERE j.job_id=#{jobId}
            """)
    void updateDocumentAfterFailure(@Param("jobId") String jobId,
                                    @Param("status") String status,
                                    @Param("now") Timestamp now);

    @Select("""
            SELECT job_id,document_id,generation_id,kb_id,owner_user_id,status,stage,attempt,max_attempts,
                   worker_id,error_message,retry_at,heartbeat_at,created_at,updated_at,started_at,completed_at
            FROM rag_ingest_job WHERE status='QUEUED' AND retry_at<=#{now}
            ORDER BY created_at LIMIT #{limit}
            """)
    List<Map<String, Object>> queuedJobs(@Param("limit") int limit, @Param("now") Timestamp now);

    @Update("""
            UPDATE rag_ingest_job SET status='QUEUED',worker_id='',error_message='worker heartbeat timeout',
              retry_at=#{now},heartbeat_at=NULL,updated_at=#{now}
            WHERE status='RUNNING' AND (heartbeat_at IS NULL OR heartbeat_at<#{staleBefore})
            """)
    int reclaimStaleJobs(@Param("staleBefore") Timestamp staleBefore, @Param("now") Timestamp now);

    @Select("""
            SELECT generation_id FROM rag_document_generation
            WHERE status='RETIRED' AND retired_at<=#{before}
            ORDER BY retired_at LIMIT #{limit}
            """)
    List<String> retiredGenerations(@Param("before") Timestamp before, @Param("limit") int limit);

    @Delete("DELETE FROM knowledge_chunk WHERE generation_id=#{generationId}")
    int deleteRetiredGenerationChunks(@Param("generationId") String generationId);

    @Delete("DELETE FROM rag_document_generation WHERE generation_id=#{generationId} AND status='RETIRED'")
    int deleteRetiredGeneration(@Param("generationId") String generationId);

    @Select("""
            SELECT COALESCE(NULLIF(c.logical_chunk_id,''),c.id) logical_chunk_id,c.vector_id,c.kb_id,c.doc_id,
              c.generation_id,c.chunk_level,c.parent_chunk_id,c.chunk_index,c.title,c.section,c.page,c.page_end,
              c.block_start,c.block_end,c.source_anchor,c.content,c.retrieval_text,c.metadata,c.token_count,
              c.source,c.tags,c.parser_version,c.chunker_version,c.owner_user_id,c.visibility
            FROM knowledge_chunk c JOIN rag_document d
              ON c.doc_id=d.document_id AND c.generation_id=d.active_generation_id
            WHERE c.owner_user_id=#{ownerUserId} AND c.kb_id=#{kbId}
            ORDER BY c.doc_id,c.chunk_level DESC,c.chunk_index
            """)
    List<Map<String, Object>> activeChunks(@Param("ownerUserId") String ownerUserId,
                                           @Param("kbId") String kbId);

    @Select("SELECT COALESCE(version,0) FROM rag_kb_version WHERE owner_user_id=#{ownerUserId} AND kb_id=#{kbId}")
    Long kbVersion(@Param("ownerUserId") String ownerUserId, @Param("kbId") String kbId);

    @Select("""
            SELECT g.generation_id,g.document_id,g.owner_user_id,g.kb_id
            FROM rag_document_generation g JOIN rag_document d
              ON g.generation_id=d.active_generation_id
            WHERE g.parser_version='legacy' AND g.vector_migrated_at IS NULL
            ORDER BY g.created_at LIMIT #{limit}
            """)
    List<Map<String, Object>> legacyGenerationsForMigration(@Param("limit") int limit);

    @Select("""
            SELECT COALESCE(NULLIF(logical_chunk_id,''),id) logical_chunk_id,vector_id,kb_id,doc_id,
              generation_id,chunk_level,parent_chunk_id,chunk_index,title,section,page,page_end,
              block_start,block_end,source_anchor,content,retrieval_text,metadata,token_count,
              source,tags,parser_version,chunker_version,owner_user_id,visibility
            FROM knowledge_chunk WHERE generation_id=#{generationId}
            ORDER BY chunk_index
            """)
    List<Map<String, Object>> generationChunks(@Param("generationId") String generationId);

    @Update("UPDATE rag_document_generation SET vector_migrated_at=#{now} WHERE generation_id=#{generationId}")
    void markLegacyGenerationMigrated(@Param("generationId") String generationId,
                                      @Param("now") Timestamp now);

    @Delete("DELETE FROM rag_ingest_job WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}")
    void deleteDocumentJobs(@Param("ownerUserId") String ownerUserId,
                            @Param("documentId") String documentId);

    @Delete("DELETE FROM knowledge_chunk WHERE doc_id=#{documentId} AND owner_user_id=#{ownerUserId}")
    void deleteDocumentChunks(@Param("ownerUserId") String ownerUserId,
                              @Param("documentId") String documentId);

    @Delete("DELETE FROM rag_document_generation WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}")
    void deleteDocumentGenerations(@Param("ownerUserId") String ownerUserId,
                                   @Param("documentId") String documentId);

    @Update("""
            UPDATE rag_document_generation SET status='RETIRED',retired_at=#{now}
            WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}
            """)
    void retireDocumentGenerations(@Param("ownerUserId") String ownerUserId,
                                   @Param("documentId") String documentId,
                                   @Param("now") Timestamp now);

    @Insert("""
            INSERT INTO rag_vector_delete_tombstone(
              document_id,owner_user_id,created_at,updated_at
            ) VALUES(#{documentId},#{ownerUserId},#{now},#{now})
            ON DUPLICATE KEY UPDATE owner_user_id=VALUES(owner_user_id),updated_at=VALUES(updated_at)
            """)
    void upsertVectorDeleteTombstone(@Param("ownerUserId") String ownerUserId,
                                     @Param("documentId") String documentId,
                                     @Param("now") Timestamp now);

    @Select("""
            SELECT document_id FROM rag_vector_delete_tombstone
            ORDER BY updated_at LIMIT #{limit}
            """)
    List<String> vectorDeleteTombstones(@Param("limit") int limit);

    @Delete("DELETE FROM rag_vector_delete_tombstone WHERE document_id=#{documentId}")
    int deleteVectorDeleteTombstone(@Param("documentId") String documentId);

    @Insert("""
            INSERT INTO rag_generation_cleanup_tombstone(
              generation_id,job_id,attempt,revision,created_at,updated_at
            ) VALUES(#{generationId},#{jobId},#{attempt},1,#{now},#{now})
            ON DUPLICATE KEY UPDATE
              job_id=VALUES(job_id),
              attempt=GREATEST(attempt,VALUES(attempt)),
              revision=rag_generation_cleanup_tombstone.revision+1,
              updated_at=VALUES(updated_at)
            """)
    void upsertGenerationCleanupTombstone(@Param("jobId") String jobId,
                                          @Param("generationId") String generationId,
                                          @Param("attempt") int attempt,
                                          @Param("now") Timestamp now);

    @Select("""
            SELECT t.generation_id,t.revision
            FROM rag_generation_cleanup_tombstone t
            LEFT JOIN rag_document_generation g ON g.generation_id=t.generation_id
            LEFT JOIN rag_ingest_job j ON j.job_id=t.job_id
            LEFT JOIN rag_document d ON d.active_generation_id=t.generation_id
            WHERE d.document_id IS NULL
              AND (g.generation_id IS NULL OR g.status IN ('FAILED','RETIRED'))
              AND (j.job_id IS NULL OR j.status NOT IN ('QUEUED','RUNNING'))
            ORDER BY t.updated_at LIMIT #{limit}
            """)
    List<Map<String, Object>> generationCleanupTombstones(@Param("limit") int limit);

    @Select("""
            SELECT DISTINCT t.generation_id,t.revision
            FROM rag_generation_cleanup_tombstone t
            LEFT JOIN rag_document_generation g ON g.generation_id=t.generation_id
            LEFT JOIN rag_document d ON d.active_generation_id=t.generation_id
            WHERE d.document_id IS NOT NULL OR g.status='ACTIVE'
            ORDER BY t.generation_id LIMIT #{limit}
            """)
    List<Map<String, Object>> activeGenerationCleanupTombstones(@Param("limit") int limit);

    @Delete("""
            DELETE c FROM knowledge_chunk c
            JOIN rag_document_generation g ON g.generation_id=c.generation_id
            WHERE c.generation_id=#{generationId} AND g.status IN ('FAILED','RETIRED')
            """)
    int deleteFailedGenerationChunks(@Param("generationId") String generationId);

    @Delete("""
            DELETE FROM rag_document_generation
            WHERE generation_id=#{generationId} AND status IN ('FAILED','RETIRED')
            """)
    int deleteFailedGeneration(@Param("generationId") String generationId);

    @Delete("DELETE FROM rag_generation_cleanup_tombstone WHERE generation_id=#{generationId}")
    int deleteGenerationCleanupTombstone(@Param("generationId") String generationId);

    @Delete("""
            DELETE FROM rag_generation_cleanup_tombstone
            WHERE generation_id=#{generationId} AND revision=#{revision}
            """)
    int deleteGenerationCleanupTombstoneRevision(@Param("generationId") String generationId,
                                                 @Param("revision") long revision);

    @Delete("""
            DELETE t FROM rag_generation_cleanup_tombstone t
            JOIN rag_document_generation g ON g.generation_id=t.generation_id
            JOIN rag_document d ON d.active_generation_id=t.generation_id
            WHERE t.generation_id=#{generationId}
              AND t.revision=#{revision}
              AND g.status='ACTIVE'
            """)
    int discardActiveGenerationCleanupTombstone(@Param("generationId") String generationId,
                                                @Param("revision") long revision);

    @Delete("DELETE FROM rag_document WHERE document_id=#{documentId} AND owner_user_id=#{ownerUserId}")
    int deleteOwnedDocument(@Param("ownerUserId") String ownerUserId,
                            @Param("documentId") String documentId);

    @Insert("""
            INSERT INTO rag_kb_version(owner_user_id,kb_id,version,updated_at)
            VALUES(#{ownerUserId},#{kbId},1,#{now})
            ON DUPLICATE KEY UPDATE version=version+1,updated_at=VALUES(updated_at)
            """)
    void incrementOwnedKbVersion(@Param("ownerUserId") String ownerUserId,
                                 @Param("kbId") String kbId,
                                 @Param("now") Timestamp now);
}

record RagIngestDocumentRow(
        String documentId,
        String kbId,
        String name,
        String contentType,
        String ownerUserId,
        String visibility,
        String objectKey,
        String sha256,
        String status,
        String lastJobId,
        Timestamp createTime,
        Timestamp updatedAt
) {
}

record RagIngestJobRow(
        String jobId,
        String documentId,
        String generationId,
        String kbId,
        String ownerUserId,
        String status,
        String stage,
        int attempt,
        int maxAttempts,
        String workerId,
        String errorMessage,
        Timestamp retryAt,
        Timestamp heartbeatAt,
        Timestamp createdAt,
        Timestamp updatedAt,
        Timestamp startedAt,
        Timestamp completedAt
) {
}

record RagIngestChunkRow(
        String storageId,
        String logicalChunkId,
        String kbId,
        String docId,
        String generationId,
        String chunkLevel,
        String parentChunkId,
        int chunkIndex,
        String title,
        String section,
        int page,
        int pageEnd,
        int blockStart,
        int blockEnd,
        String sourceAnchor,
        String content,
        String retrievalText,
        String metadataJson,
        String vectorId,
        int tokenCount,
        String source,
        String tagsJson,
        String parserVersion,
        String chunkerVersion,
        String ownerUserId,
        String visibility,
        Timestamp createTime
) {
}
