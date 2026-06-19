package com.example.agentplatform.dao.rag;

import com.example.agentplatform.domain.rag.RagEvalDataset;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvalRun;
import com.example.agentplatform.domain.rag.RagEvalRunItem;
import com.example.agentplatform.domain.rag.RagEvaluationResult;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public class EvalCatalog {
    private final RagMysql mysql;

    private EvalCatalog(RagMysql mysql) {
        this.mysql = mysql;
    }

    public static EvalCatalog fromEnv(RagMapper ragMapper) {
        return new EvalCatalog(RagMysql.fromEnv(ragMapper));
    }

    public RagEvalDataset createDataset(String kbId, String name, String description, List<RagEvalQuestion> questions) {
        if (!mysql.enabled()) {
            return new RagEvalDataset(UUID.randomUUID().toString(), kbId, name, description, Instant.now(), questions == null ? 0 : questions.size());
        }
        return mysql.createDataset(kbId, name, description, questions == null ? List.of() : questions);
    }

    public List<RagEvalDataset> datasets() {
        return mysql.enabled() ? mysql.datasets() : List.of();
    }

    public List<RagEvalQuestion> questions(String datasetId) {
        return mysql.enabled() ? mysql.questions(datasetId) : List.of();
    }

    public RagEvalRun createRun(String datasetId, String kbId, String name, Map<String, Object> config) {
        if (!mysql.enabled()) {
            Instant now = Instant.now();
            return new RagEvalRun(UUID.randomUUID().toString(), datasetId, kbId, name, "RUNNING", now, now, now, Map.of());
        }
        return mysql.createRun(datasetId, kbId, name, config);
    }

    public void completeRun(String runId, RagEvaluationResult result, List<RagEvalRunItem> items) {
        if (mysql.enabled()) {
            mysql.completeRun(runId, result, items == null ? List.of() : items);
        }
    }

    public void failRun(String runId, String errorMessage) {
        if (mysql.enabled()) {
            mysql.failRun(runId, errorMessage);
        }
    }

    public List<RagEvalRun> runs() {
        return mysql.enabled() ? mysql.runs() : List.of();
    }

    public Optional<RagEvalRun> run(String runId) {
        return mysql.enabled() ? mysql.run(runId) : Optional.empty();
    }

    public List<RagEvalRunItem> runItems(String runId) {
        return mysql.enabled() ? mysql.runItems(runId) : List.of();
    }
}
