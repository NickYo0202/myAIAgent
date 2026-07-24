package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.DocumentSummary;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.RagDocumentRecord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class KnowledgeSnapshotRefresher implements PublishedGenerationListener {
    private final IngestionRepository repository;
    private final KnowledgeBase knowledgeBase;
    private final Map<String, Long> loadedVersions = new HashMap<>();
    private final Map<String, Set<String>> loadedKnowledgeBases = new HashMap<>();

    public KnowledgeSnapshotRefresher(IngestionRepository repository, KnowledgeBase knowledgeBase) {
        this.repository = repository;
        this.knowledgeBase = knowledgeBase;
    }

    public synchronized void refreshIfChanged(String ownerUserId) {
        List<RagDocumentRecord> documents = repository.documents(ownerUserId);
        Set<String> currentKnowledgeBases = new LinkedHashSet<>();
        documents.forEach(document -> currentKnowledgeBases.add(document.kbId()));
        Set<String> queryKnowledgeBases = new LinkedHashSet<>(currentKnowledgeBases);
        if (queryKnowledgeBases.isEmpty()) {
            queryKnowledgeBases.add("default");
        }
        boolean changed = !currentKnowledgeBases.equals(
                loadedKnowledgeBases.getOrDefault(ownerUserId, Set.of()))
                || queryKnowledgeBases.stream()
                .anyMatch(kbId -> loadedVersions.getOrDefault(key(ownerUserId, kbId), -1L)
                        != repository.kbVersion(ownerUserId, kbId));
        if (!changed) {
            return;
        }
        List<KnowledgeChunk> chunks = new ArrayList<>();
        Set<String> previouslyLoaded = loadedKnowledgeBases.getOrDefault(ownerUserId, Set.of());
        for (String kbId : previouslyLoaded) {
            if (!currentKnowledgeBases.contains(kbId)) {
                loadedVersions.remove(key(ownerUserId, kbId));
            }
        }
        for (String kbId : queryKnowledgeBases) {
            chunks.addAll(repository.activeChunks(ownerUserId, kbId));
            loadedVersions.put(key(ownerUserId, kbId), repository.kbVersion(ownerUserId, kbId));
        }
        loadedKnowledgeBases.put(ownerUserId, Set.copyOf(currentKnowledgeBases));
        knowledgeBase.replaceOwnerSnapshot(ownerUserId, documents.stream().map(this::summary).toList(), chunks);
    }

    @Override
    public synchronized void published(RagDocumentRecord document, List<KnowledgeChunk> chunks) {
        loadedVersions.remove(key(document.ownerUserId(), document.kbId()));
        refreshIfChanged(document.ownerUserId());
    }

    private DocumentSummary summary(RagDocumentRecord document) {
        return new DocumentSummary(
                document.documentId(), document.name(), document.contentType(), document.chunkCount(),
                document.createTime(), document.ownerUserId(), document.visibility(), document.status().name(),
                document.lastJobId(), document.version(), !document.objectKey().isBlank(),
                document.activeGenerationId(), document.updatedAt());
    }

    private String key(String ownerUserId, String kbId) {
        return ownerUserId + ":" + kbId;
    }
}
