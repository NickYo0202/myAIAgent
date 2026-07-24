package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.LegacyGenerationCandidate;
import com.example.agentplatform.domain.rag.Vector;
import com.example.agentplatform.util.rag.embedding.EmbeddingModel;
import com.example.agentplatform.util.rag.vector.VectorStore;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

public class LegacyChunkMigrationService {
    private final IngestionRepository repository;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;
    private final Clock clock;

    public LegacyChunkMigrationService(IngestionRepository repository,
                                       EmbeddingModel embeddingModel,
                                       VectorStore vectorStore,
                                       Clock clock) {
        this.repository = repository;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.clock = clock;
    }

    public void migrateOnce() {
        for (LegacyGenerationCandidate generation : repository.legacyGenerationsForMigration(5)) {
            try {
                migrate(generation);
                repository.markLegacyGenerationMigrated(generation.generationId(), clock.instant());
            } catch (RuntimeException ignored) {
                // Leave vector_migrated_at null so the next compensation pass retries.
            }
        }
    }

    private void migrate(LegacyGenerationCandidate generation) {
        List<KnowledgeChunk> children = repository.generationChunks(generation.generationId()).stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .map(this::withGenerationStorageId)
                .toList();
        List<Vector> vectors = new ArrayList<>(children.size());
        for (int start = 0; start < children.size(); start += 32) {
            int end = Math.min(children.size(), start + 32);
            vectors.addAll(embeddingModel.embedBatch(children.subList(start, end).stream()
                    .map(KnowledgeChunk::retrievalText)
                    .toList()));
        }
        for (int start = 0; start < children.size(); start += 100) {
            int end = Math.min(children.size(), start + 100);
            vectorStore.writeBatch(children.subList(start, end), vectors.subList(start, end));
        }
        if (!vectorStore.flushAndVerify(generation.generationId(), children.size())) {
            throw new IllegalStateException("旧 generation 的 Milvus v2 可见性校验失败。");
        }
    }

    private KnowledgeChunk withGenerationStorageId(KnowledgeChunk chunk) {
        return new KnowledgeChunk(
                chunk.id(), chunk.documentId(), chunk.kbId(), chunk.source(), chunk.title(), chunk.section(),
                chunk.page(), chunk.chunkIndex(), chunk.content(), chunk.tags(), chunk.tokenCount(),
                chunk.metadata(), ChunkStorageIds.forGeneration(chunk.generationId(), chunk.id()),
                chunk.sparseVectorId(), chunk.score(), chunk.ownerUserId(), chunk.visibility(),
                chunk.generationId(), chunk.chunkLevel(), chunk.parentChunkId(), chunk.pageEnd(),
                chunk.sourceAnchor(), chunk.retrievalText(), chunk.parserVersion(), chunk.chunkerVersion(),
                chunk.blockStart(), chunk.blockEnd());
    }
}
