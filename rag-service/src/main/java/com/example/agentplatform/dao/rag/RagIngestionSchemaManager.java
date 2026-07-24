package com.example.agentplatform.dao.rag;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Objects;

@Component
public class RagIngestionSchemaManager {
    private final RagMapper ragMapper;
    private final RagIngestionMapper ingestionMapper;
    private boolean initialized;

    public RagIngestionSchemaManager(RagMapper ragMapper, RagIngestionMapper ingestionMapper) {
        this.ragMapper = ragMapper;
        this.ingestionMapper = ingestionMapper;
    }

    @Transactional
    public synchronized void initialize() {
        if (initialized) {
            return;
        }
        boolean locked = false;
        try {
            locked = Objects.equals(ragMapper.acquireSchemaLock(), 1);
            if (!locked) {
                throw new IllegalStateException("获取 RAG schema migration named lock 超时。");
            }
            ragMapper.createDocumentTable();
            ragMapper.createChunkTable();
            ragMapper.createEvalDatasetTable();
            ragMapper.createEvalQuestionTable();
            ragMapper.createEvalRunTable();
            ragMapper.createEvalRunItemTable();
            addDocumentColumn("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addDocumentColumn("visibility", "VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'");
            addDocumentColumn("kb_id", "VARCHAR(64) NOT NULL DEFAULT 'default'");
            addDocumentColumn("object_key", "VARCHAR(1024) NOT NULL DEFAULT ''");
            addDocumentColumn("sha256", "CHAR(64) NOT NULL DEFAULT ''");
            addDocumentColumn("status", "VARCHAR(32) NOT NULL DEFAULT 'READY'");
            addDocumentColumn("active_generation_id", "VARCHAR(128) NOT NULL DEFAULT ''");
            addDocumentColumn("version", "BIGINT NOT NULL DEFAULT 0");
            addDocumentColumn("last_job_id", "VARCHAR(64) NOT NULL DEFAULT ''");
            addDocumentColumn("updated_time", "DATETIME NULL");
            addChunkColumn("page", "INT DEFAULT 0");
            addChunkColumn("source", "VARCHAR(512)");
            addChunkColumn("tags", "JSON");
            addChunkColumn("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addChunkColumn("visibility", "VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'");
            addChunkColumn("logical_chunk_id", "VARCHAR(255) NOT NULL DEFAULT ''");
            addChunkColumn("generation_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy'");
            addChunkColumn("chunk_level", "VARCHAR(16) NOT NULL DEFAULT 'CHILD'");
            addChunkColumn("parent_chunk_id", "VARCHAR(255) NOT NULL DEFAULT ''");
            addChunkColumn("page_end", "INT DEFAULT 0");
            addChunkColumn("block_start", "INT DEFAULT 0");
            addChunkColumn("block_end", "INT DEFAULT 0");
            addChunkColumn("source_anchor", "VARCHAR(1024) NOT NULL DEFAULT ''");
            addChunkColumn("retrieval_text", "MEDIUMTEXT");
            addChunkColumn("parser_version", "VARCHAR(64) NOT NULL DEFAULT ''");
            addChunkColumn("chunker_version", "VARCHAR(64) NOT NULL DEFAULT ''");
            ragMapper.widenDocumentGenerationId();
            ragMapper.widenChunkGenerationId();
            addEvalDatasetColumn("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addEvalRunColumn("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addEvalQuestionColumn("expected_answer", "TEXT");
            addEvalQuestionColumn("category", "VARCHAR(128)");
            ingestionMapper.createGenerationTable();
            try {
                ingestionMapper.addGenerationMigrationColumn();
            } catch (Exception exception) {
                if (!duplicateColumn(exception)) {
                    throw exception;
                }
            }
            ingestionMapper.createJobTable();
            ingestionMapper.createKbVersionTable();
            ingestionMapper.createVectorDeleteTombstoneTable();
            ingestionMapper.createGenerationCleanupTombstoneTable();
            try {
                ingestionMapper.addGenerationCleanupRevisionColumn();
            } catch (Exception exception) {
                if (!duplicateColumn(exception)) {
                    throw exception;
                }
            }
            ingestionMapper.backfillLegacyGenerations();
            ingestionMapper.backfillLegacyChunks();
            ingestionMapper.backfillLegacyDocuments();
            ingestionMapper.backfillKbVersions();
            initialized = true;
        } catch (Exception exception) {
            throw new IllegalStateException("初始化异步导入 schema 失败：" + exception.getMessage(), exception);
        } finally {
            if (locked) {
                try {
                    ragMapper.releaseSchemaLock();
                } catch (Exception ignored) {
                    // Connection close will release the named lock if explicit release fails.
                }
            }
        }
    }

    private void addDocumentColumn(String column, String definition) {
        try {
            ragMapper.addDocumentColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!duplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addChunkColumn(String column, String definition) {
        try {
            ragMapper.addChunkColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!duplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addEvalDatasetColumn(String column, String definition) {
        try {
            ragMapper.addEvalDatasetColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!duplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addEvalRunColumn(String column, String definition) {
        try {
            ragMapper.addEvalRunColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!duplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addEvalQuestionColumn(String column, String definition) {
        try {
            ragMapper.addEvalQuestionColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!duplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private boolean duplicateColumn(Exception exception) {
        String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(Locale.ROOT);
        return message.contains("duplicate column");
    }
}
