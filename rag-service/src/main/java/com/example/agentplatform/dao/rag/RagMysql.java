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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;

import java.time.Instant;
import java.util.*;

public class RagMysql {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final boolean enabled;
    private final RagMapper mapper;

    private RagMysql(boolean enabled, RagMapper mapper) {
        this.enabled = enabled;
        this.mapper = mapper;
    }

    static RagMysql fromEnv(RagMapper mapper) {
        String storage = Optional.ofNullable(System.getenv("RAG_STORAGE")).orElse("mysql").trim();
        boolean enabled = "mysql".equalsIgnoreCase(storage) && mapper != null;
        return new RagMysql(enabled, mapper);
    }

    public boolean enabled() {
        return enabled;
    }

    public List<DocumentSummary> loadDocuments() {
        try {
            return mapper.loadDocuments().stream()
                    .map(row -> new DocumentSummary(
                            stringColumn(row, "document_id"),
                            stringColumn(row, "name"),
                            stringColumn(row, "content_type"),
                            intColumn(row, "chunk_count"),
                            instantColumn(row, "create_time"),
                            stringColumn(row, "owner_user_id"),
                            stringColumn(row, "visibility"),
                            stringColumn(row, "status"),
                            stringColumn(row, "last_job_id"),
                            longColumn(row, "version"),
                            !stringColumn(row, "object_key").isBlank(),
                            stringColumn(row, "active_generation_id"),
                            nullableInstantColumn(row, "updated_time", instantColumn(row, "create_time"))
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 MySQL 知识库文档失败：" + exception.getMessage(), exception);
        }
    }

    public void replaceDocuments(List<DocumentSummary> documents) {
        try {
            mapper.deleteDocuments();
            List<RagDocumentRow> rows = documents.stream()
                    .map(document -> new RagDocumentRow(document.documentId(), document.name(), document.contentType(), document.chunkCount(), document.ownerUserId(), document.visibility(), Timestamp.from(document.createTime())))
                    .toList();
            if (!rows.isEmpty()) {
                mapper.insertDocuments(rows);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("保存 MySQL 知识库文档失败：" + exception.getMessage(), exception);
        }
    }

    public List<KnowledgeChunk> loadChunks() {
        try {
            return mapper.loadChunks().stream()
                    .map(row -> new KnowledgeChunk(
                            stringColumn(row, "id"),
                            stringColumn(row, "doc_id"),
                            stringColumn(row, "kb_id"),
                            stringColumn(row, "source"),
                            stringColumn(row, "title"),
                            stringColumn(row, "section"),
                            intColumn(row, "page"),
                            intColumn(row, "chunk_index"),
                            stringColumn(row, "content"),
                            readStringList(stringColumn(row, "tags")),
                            intColumn(row, "token_count"),
                            readMap(stringColumn(row, "metadata")),
                            stringColumn(row, "vector_id"),
                            stringColumn(row, "sparse_vector_id"),
                            0,
                            stringColumn(row, "owner_user_id"),
                            stringColumn(row, "visibility"),
                            stringColumn(row, "generation_id"),
                            stringColumn(row, "chunk_level"),
                            stringColumn(row, "parent_chunk_id"),
                            intColumn(row, "page_end"),
                            stringColumn(row, "source_anchor"),
                            stringColumn(row, "retrieval_text"),
                            stringColumn(row, "parser_version"),
                            stringColumn(row, "chunker_version"),
                            intColumn(row, "block_start"),
                            intColumn(row, "block_end")
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 MySQL 知识库切片失败：" + exception.getMessage(), exception);
        }
    }

    public void replaceChunks(List<KnowledgeChunk> chunks) {
        try {
            mapper.deleteChunks();
            Timestamp now = Timestamp.from(Instant.now());
            List<RagChunkRow> rows = chunks.stream()
                    .map(chunk -> new RagChunkRow(
                            chunk.id(),
                            chunk.kbId(),
                            chunk.documentId(),
                            chunk.chunkIndex(),
                            chunk.title(),
                            chunk.section(),
                            chunk.page(),
                            chunk.content(),
                            "",
                            writeJson(chunk.metadata()),
                            chunk.vectorId(),
                            chunk.sparseVectorId(),
                            chunk.tokenCount(),
                            chunk.source(),
                            writeJson(chunk.tags()),
                            chunk.ownerUserId(),
                            chunk.visibility(),
                            now
                    ))
                    .toList();
            if (!rows.isEmpty()) {
                mapper.insertChunks(rows);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("保存 MySQL 知识库切片失败：" + exception.getMessage(), exception);
        }
    }

    public RagEvalDataset createDataset(String ownerUserId, String kbId, String name, String description, List<RagEvalQuestion> questions) {
        String datasetId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        try {
            mapper.insertDataset(new RagEvalDatasetRow(datasetId, kbId, name, description, ownerUserId, Timestamp.from(now)));
            List<RagEvalQuestionRow> rows = questions.stream()
                    .map(question -> new RagEvalQuestionRow(
                            UUID.randomUUID().toString(),
                            datasetId,
                            question.question(),
                            "",
                            writeJson(question.expectedChunkIds() == null ? List.of() : question.expectedChunkIds()),
                            writeJson(question.answerKeywords() == null ? List.of() : question.answerKeywords()),
                            question.expectedAnswer() == null ? "" : question.expectedAnswer(),
                            question.category() == null ? "" : question.category(),
                            Timestamp.from(now)
                    ))
                    .toList();
            if (!rows.isEmpty()) {
                mapper.insertQuestions(rows);
            }
            return new RagEvalDataset(datasetId, kbId, name, description, now, questions.size(), ownerUserId);
        } catch (Exception exception) {
            throw new IllegalStateException("创建 RAG 评测集失败：" + exception.getMessage(), exception);
        }
    }

    public List<RagEvalDataset> datasets() {
        try {
            return mapper.datasets().stream()
                    .map(row -> new RagEvalDataset(
                            stringColumn(row, "id"),
                            stringColumn(row, "kb_id"),
                            stringColumn(row, "name"),
                            stringColumn(row, "description"),
                            instantColumn(row, "create_time"),
                            intColumn(row, "question_count"),
                            stringColumn(row, "owner_user_id")
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测集失败：" + exception.getMessage(), exception);
        }
    }

    public List<RagEvalQuestion> questions(String datasetId) {
        try {
            return mapper.questions(datasetId).stream()
                    .map(row -> new RagEvalQuestion(
                            stringColumn(row, "id"),
                            stringColumn(row, "question"),
                            readStringList(stringColumn(row, "expected_chunk_ids")),
                            readStringList(stringColumn(row, "answer_keywords")),
                            stringColumn(row, "expected_answer"),
                            stringColumn(row, "category")
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测问题失败：" + exception.getMessage(), exception);
        }
    }

    public RagEvalQuestion addQuestion(String ownerUserId, String datasetId, RagEvalQuestion question) {
        ensureDatasetExists(ownerUserId, datasetId);
        validateQuestion(question);
        String questionId = question.questionId() == null || question.questionId().isBlank() ? UUID.randomUUID().toString() : question.questionId();
        Instant now = Instant.now();
        RagEvalQuestion saved = new RagEvalQuestion(questionId, question.question(), question.expectedChunkIds(), question.answerKeywords(), question.expectedAnswer(), question.category());
        try {
            mapper.insertQuestion(new RagEvalQuestionRow(
                    questionId,
                    datasetId,
                    saved.question(),
                    "",
                    writeJson(saved.expectedChunkIds()),
                    writeJson(saved.answerKeywords()),
                    saved.expectedAnswer(),
                    saved.category(),
                    Timestamp.from(now)
            ));
            return saved;
        } catch (Exception exception) {
            throw new IllegalStateException("新增 RAG 评测问题失败：" + exception.getMessage(), exception);
        }
    }

    public RagEvalQuestion updateQuestion(String ownerUserId, String datasetId, String questionId, RagEvalQuestion question) {
        ensureDatasetExists(ownerUserId, datasetId);
        validateQuestion(question);
        RagEvalQuestion updated = new RagEvalQuestion(questionId, question.question(), question.expectedChunkIds(), question.answerKeywords(), question.expectedAnswer(), question.category());
        try {
            int rows = mapper.updateQuestion(
                    datasetId,
                    questionId,
                    updated.question(),
                    writeJson(updated.expectedChunkIds()),
                    writeJson(updated.answerKeywords()),
                    updated.expectedAnswer(),
                    updated.category()
            );
            if (rows == 0) {
                throw new IllegalArgumentException("评测问题不存在。");
            }
            return updated;
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("更新 RAG 评测问题失败：" + exception.getMessage(), exception);
        }
    }

    public void deleteQuestion(String ownerUserId, String datasetId, String questionId) {
        ensureDatasetExists(ownerUserId, datasetId);
        try {
            int rows = mapper.deleteQuestion(datasetId, questionId);
            if (rows == 0) {
                throw new IllegalArgumentException("评测问题不存在。");
            }
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("删除 RAG 评测问题失败：" + exception.getMessage(), exception);
        }
    }

    public RagEvalRun createRun(String ownerUserId, String datasetId, String kbId, String name, Map<String, Object> config) {
        String runId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        try {
            mapper.insertRun(new RagEvalRunRow(runId, datasetId, kbId, name, "RUNNING", writeJson(config), "{}", ownerUserId, Timestamp.from(now), Timestamp.from(now), null));
            return new RagEvalRun(runId, datasetId, kbId, name, "RUNNING", now, now, now, Map.of(), ownerUserId);
        } catch (Exception exception) {
            throw new IllegalStateException("创建 RAG 评测运行失败：" + exception.getMessage(), exception);
        }
    }

    public void completeRun(String runId, RagEvaluationResult result, List<RagEvalRunItem> items) {
        Instant now = Instant.now();
        try {
            if (items != null && !items.isEmpty()) {
                List<RagEvalRunItemRow> rows = items.stream()
                        .map(item -> new RagEvalRunItemRow(
                                item.itemId(),
                                item.runId(),
                                item.question(),
                                item.expectedAnswer(),
                                item.answer(),
                                writeJson(item.returnedChunkIds()),
                                item.hit(),
                                item.firstRank(),
                                item.contextPrecision(),
                                item.contextRecall(),
                                item.answerRelevancy(),
                                item.faithfulness(),
                                item.hallucinated(),
                                item.refused(),
                                item.errorMessage(),
                                Timestamp.from(now)
                        ))
                        .toList();
                mapper.insertRunItems(rows);
            }
            mapper.updateRunResult(runId, "COMPLETED", writeJson(metrics(result)), Timestamp.from(now));
        } catch (Exception exception) {
            mapper.updateRunResult(runId, "FAILED", writeJson(Map.of("error", exception.getMessage())), Timestamp.from(now));
            throw new IllegalStateException("保存 RAG 评测运行结果失败：" + exception.getMessage(), exception);
        }
    }

    public void failRun(String runId, String errorMessage) {
        try {
            mapper.failRun(runId, writeJson(Map.of("error", errorMessage == null ? "" : errorMessage)), Timestamp.from(Instant.now()));
        } catch (Exception exception) {
            throw new IllegalStateException("标记 RAG 评测运行失败状态失败：" + exception.getMessage(), exception);
        }
    }

    public List<RagEvalRun> runs() {
        try {
            return mapper.runs().stream().map(this::toRun).toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测运行列表失败：" + exception.getMessage(), exception);
        }
    }

    public Optional<RagEvalRun> run(String runId) {
        try {
            Map<String, Object> row = mapper.run(runId);
            return row == null || row.isEmpty() ? Optional.empty() : Optional.of(toRun(row));
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测运行失败：" + exception.getMessage(), exception);
        }
    }

    public List<RagEvalRunItem> runItems(String runId) {
        try {
            return mapper.runItems(runId).stream()
                    .map(row -> new RagEvalRunItem(
                            stringColumn(row, "id"),
                            stringColumn(row, "run_id"),
                            stringColumn(row, "question"),
                            stringColumn(row, "expected_answer"),
                            stringColumn(row, "answer_text"),
                            readStringList(stringColumn(row, "returned_chunk_ids")),
                            booleanColumn(row, "hit"),
                            intColumn(row, "first_rank"),
                            doubleColumn(row, "context_precision"),
                            doubleColumn(row, "context_recall"),
                            doubleColumn(row, "answer_relevancy"),
                            doubleColumn(row, "faithfulness"),
                            booleanColumn(row, "hallucinated"),
                            booleanColumn(row, "refused"),
                            stringColumn(row, "error_message")
                    ))
                    .toList();
        } catch (Exception exception) {
            throw new IllegalStateException("加载 RAG 评测明细失败：" + exception.getMessage(), exception);
        }
    }

    private RagEvalRun toRun(Map<String, Object> row) {
        return new RagEvalRun(
                stringColumn(row, "id"),
                stringColumn(row, "dataset_id"),
                stringColumn(row, "kb_id"),
                stringColumn(row, "name"),
                stringColumn(row, "status"),
                instantColumn(row, "create_time"),
                instantColumn(row, "start_time"),
                instantColumn(row, "end_time"),
                readMap(stringColumn(row, "metrics")),
                stringColumn(row, "owner_user_id")
        );
    }

    private Map<String, Object> metrics(RagEvaluationResult result) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("total", result.total());
        values.put("hitRateAtK", result.hitRateAtK());
        values.put("recallAtK", result.recallAtK());
        values.put("mrr", result.mrr());
        values.put("contextPrecision", result.contextPrecision());
        values.put("contextRecall", result.contextRecall());
        values.put("answerRelevancy", result.answerRelevancy());
        values.put("faithfulness", result.faithfulness());
        values.put("hallucinationRate", result.hallucinationRate());
        values.put("refusalRate", result.refusalRate());
        values.put("passed", result.passed());
        values.put("failureReasons", result.failureReasons());
        values.put("thresholds", result.thresholds());
        values.put("diagnosis", result.diagnosis());
        values.put("strategyVersion", result.strategyVersion());
        values.put("sampleSizeWarning", result.sampleSizeWarning());
        return Map.copyOf(values);
    }

    private void validateQuestion(RagEvalQuestion question) {
        if (question == null || question.question() == null || question.question().isBlank()) {
            throw new IllegalArgumentException("评测问题不能为空。");
        }
    }

    private void ensureDatasetExists(String ownerUserId, String datasetId) {
        if (datasetId == null || datasetId.isBlank()) {
            throw new IllegalArgumentException("评测集不存在。");
        }
        try {
            if (mapper.datasetCount(datasetId, ownerUserId) <= 0) {
                throw new IllegalArgumentException("评测集不存在。");
            }
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("校验 RAG 评测集失败：" + exception.getMessage(), exception);
        }
    }

    private void initSchema() {
        boolean locked = false;
        try {
            locked = Objects.equals(mapper.acquireSchemaLock(), 1);
            if (!locked) {
                throw new IllegalStateException("获取 RAG schema migration named lock 超时。");
            }
            mapper.createDocumentTable();
            mapper.createChunkTable();
            mapper.createEvalDatasetTable();
            mapper.createEvalQuestionTable();
            mapper.createEvalRunTable();
            mapper.createEvalRunItemTable();
            addDocumentColumnIfMissing("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addDocumentColumnIfMissing("visibility", "VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'");
            addDocumentColumnIfMissing("kb_id", "VARCHAR(64) NOT NULL DEFAULT 'default'");
            addDocumentColumnIfMissing("object_key", "VARCHAR(1024) NOT NULL DEFAULT ''");
            addDocumentColumnIfMissing("sha256", "CHAR(64) NOT NULL DEFAULT ''");
            addDocumentColumnIfMissing("status", "VARCHAR(32) NOT NULL DEFAULT 'READY'");
            addDocumentColumnIfMissing("active_generation_id", "VARCHAR(128) NOT NULL DEFAULT ''");
            addDocumentColumnIfMissing("version", "BIGINT NOT NULL DEFAULT 0");
            addDocumentColumnIfMissing("last_job_id", "VARCHAR(64) NOT NULL DEFAULT ''");
            addDocumentColumnIfMissing("updated_time", "DATETIME NULL");
            addChunkColumnIfMissing("page", "INT DEFAULT 0");
            addChunkColumnIfMissing("source", "VARCHAR(512)");
            addChunkColumnIfMissing("tags", "JSON");
            addChunkColumnIfMissing("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addChunkColumnIfMissing("visibility", "VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'");
            addChunkColumnIfMissing("logical_chunk_id", "VARCHAR(255) NOT NULL DEFAULT ''");
            addChunkColumnIfMissing("generation_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy'");
            addChunkColumnIfMissing("chunk_level", "VARCHAR(16) NOT NULL DEFAULT 'CHILD'");
            addChunkColumnIfMissing("parent_chunk_id", "VARCHAR(255) NOT NULL DEFAULT ''");
            addChunkColumnIfMissing("page_end", "INT DEFAULT 0");
            addChunkColumnIfMissing("block_start", "INT DEFAULT 0");
            addChunkColumnIfMissing("block_end", "INT DEFAULT 0");
            addChunkColumnIfMissing("source_anchor", "VARCHAR(1024) NOT NULL DEFAULT ''");
            addChunkColumnIfMissing("retrieval_text", "MEDIUMTEXT");
            addChunkColumnIfMissing("parser_version", "VARCHAR(64) NOT NULL DEFAULT ''");
            addChunkColumnIfMissing("chunker_version", "VARCHAR(64) NOT NULL DEFAULT ''");
            addEvalDatasetColumnIfMissing("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addEvalRunColumnIfMissing("owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
            addEvalQuestionColumnIfMissing("expected_answer", "TEXT");
            addEvalQuestionColumnIfMissing("category", "VARCHAR(128)");
        } catch (Exception exception) {
            throw new IllegalStateException("初始化 MySQL RAG 表失败：" + exception.getMessage(), exception);
        } finally {
            if (locked) {
                try {
                    mapper.releaseSchemaLock();
                } catch (Exception ignored) {
                    // Connection close will release the named lock if explicit release fails.
                }
            }
        }
    }

    private void addChunkColumnIfMissing(String column, String definition) {
        try {
            mapper.addChunkColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!isDuplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addDocumentColumnIfMissing(String column, String definition) {
        try {
            mapper.addDocumentColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!isDuplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addEvalDatasetColumnIfMissing(String column, String definition) {
        try {
            mapper.addEvalDatasetColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!isDuplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addEvalRunColumnIfMissing(String column, String definition) {
        try {
            mapper.addEvalRunColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!isDuplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private void addEvalQuestionColumnIfMissing(String column, String definition) {
        try {
            mapper.addEvalQuestionColumnIfMissing(column, definition);
        } catch (Exception exception) {
            if (!isDuplicateColumn(exception)) {
                throw exception;
            }
        }
    }

    private boolean isDuplicateColumn(Exception exception) {
        String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(Locale.ROOT);
        return message.contains("duplicate column") || message.contains("duplicate column name");
    }

    private String writeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            Object value = OBJECT_MAPPER.readValue(json, Object.class);
            if (value instanceof List<?> list) {
                return list.stream().map(String::valueOf).toList();
            }
        } catch (Exception ignored) {
            return Arrays.stream(json.split(",")).map(String::trim).filter(item -> !item.isBlank()).toList();
        }
        return List.of();
    }

    private String stringColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        return value == null ? "" : String.valueOf(value);
    }

    private double doubleColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    private boolean booleanColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private int intColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private long longColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private Instant instantColumn(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return Instant.now();
        }
    }

    private Instant nullableInstantColumn(Map<String, Object> row, String column, Instant fallback) {
        Object value = columnValue(row, column);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private Object columnValue(Map<String, Object> row, String column) {
        if (row.containsKey(column)) {
            return row.get(column);
        }
        String camelCase = toCamelCase(column);
        if (row.containsKey(camelCase)) {
            return row.get(camelCase);
        }
        String upperCase = column.toUpperCase(Locale.ROOT);
        if (row.containsKey(upperCase)) {
            return row.get(upperCase);
        }
        return null;
    }

    private String toCamelCase(String value) {
        StringBuilder result = new StringBuilder();
        boolean upperNext = false;
        for (char ch : value.toCharArray()) {
            if (ch == '_') {
                upperNext = true;
            } else if (upperNext) {
                result.append(Character.toUpperCase(ch));
                upperNext = false;
            } else {
                result.append(ch);
            }
        }
        return result.toString();
    }
}
