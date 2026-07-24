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

public record DocumentSummary(String documentId, String name, String contentType, int chunkCount, Instant createTime,
                              String ownerUserId, String visibility, String status, String recentJobId,
                              long version, boolean canReindex, String activeGenerationId, Instant updatedAt) {
    public DocumentSummary(String documentId, String name, String contentType, int chunkCount, Instant createTime) {
        this(documentId, name, contentType, chunkCount, createTime, "legacy-user", "PRIVATE");
    }

    public DocumentSummary(String documentId, String name, String contentType, int chunkCount, Instant createTime,
                           String ownerUserId, String visibility) {
        this(documentId, name, contentType, chunkCount, createTime, ownerUserId, visibility, "READY", "",
                0, false, "legacy-" + documentId, createTime);
    }

    public DocumentSummary {
        ownerUserId = ownerUserId == null || ownerUserId.isBlank() ? "legacy-user" : ownerUserId.trim();
        visibility = visibility == null || visibility.isBlank() ? "PRIVATE" : visibility.trim().toUpperCase(Locale.ROOT);
        status = status == null || status.isBlank() ? "READY" : status.trim().toUpperCase(Locale.ROOT);
        recentJobId = recentJobId == null ? "" : recentJobId;
        activeGenerationId = activeGenerationId == null ? "" : activeGenerationId;
        updatedAt = updatedAt == null ? createTime : updatedAt;
    }
}
