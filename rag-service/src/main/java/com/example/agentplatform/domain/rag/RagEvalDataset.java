package com.example.agentplatform.domain.rag;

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

public record RagEvalDataset(String datasetId, String kbId, String name, String description, Instant createTime,
                             int questionCount, String ownerUserId) {
    public RagEvalDataset(String datasetId, String kbId, String name, String description, Instant createTime, int questionCount) {
        this(datasetId, kbId, name, description, createTime, questionCount, "legacy-user");
    }

    public RagEvalDataset {
        ownerUserId = ownerUserId == null || ownerUserId.isBlank() ? "legacy-user" : ownerUserId.trim();
    }
}
