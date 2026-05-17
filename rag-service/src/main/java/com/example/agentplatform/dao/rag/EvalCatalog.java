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

import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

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
}
