package com.example.agentplatform.util.rag.vector;

import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.Vector;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MilvusVectorStoreTest {
    @Test
    void dualReadKeepsLegacyCandidatesEvenWhenV2AlreadyFillsRequestedTopK() {
        KnowledgeChunk v2Shared = chunk("shared", 0.7);
        KnowledgeChunk v2Only = chunk("v2-only", 0.9);
        KnowledgeChunk legacyShared = chunk("shared", 0.99);
        KnowledgeChunk legacyOnly = chunk("legacy-only", 0.8);

        List<KnowledgeChunk> merged = MilvusVectorStore.mergeDualReadCandidates(
                List.of(v2Shared, v2Only),
                List.of(legacyShared, legacyOnly),
                4);

        assertEquals(List.of("v2-only", "legacy-only", "shared"),
                merged.stream().map(KnowledgeChunk::id).toList());
        assertSame(v2Shared, merged.stream()
                .filter(chunk -> chunk.id().equals("shared"))
                .findFirst()
                .orElseThrow());
    }

    @Test
    void legacyFilterContainsOnlyCurrentOwnersActiveChunkIds() {
        String filter = MilvusVectorStore.legacyIdFilter(
                List.of("owner-a-child", "quoted\"child"));

        assertTrue(filter.startsWith("id in ["));
        assertTrue(filter.contains("\"owner-a-child\""));
        assertTrue(filter.contains("\"quoted\\\"child\""));
    }

    @Test
    void fallbackWrapperPassesLegacyActiveChunkIdsToPrimaryStore() {
        RecordingScopedVectorStore primary = new RecordingScopedVectorStore(List.of(chunk("legacy", 0.8)));
        RecordingScopedVectorStore fallback = new RecordingScopedVectorStore(List.of());
        FallbackVectorStore store = new FallbackVectorStore(primary, fallback);
        Set<String> activeChunkIds = Set.of("legacy", "current-child");

        List<KnowledgeChunk> hits = store.search(
                "query", new Vector(new double[]{1}), 5,
                "owner-a", "default", Set.of("generation-a"), activeChunkIds);

        assertEquals(List.of("legacy"), hits.stream().map(KnowledgeChunk::id).toList());
        assertEquals(activeChunkIds, fallback.activeChunkIds);
        assertEquals(activeChunkIds, primary.activeChunkIds);
    }

    @Test
    void fallbackWrapperKeepsBatchWriteAndFlushOnPrimaryStore() {
        RecordingScopedVectorStore primary = new RecordingScopedVectorStore(List.of());
        RecordingScopedVectorStore fallback = new RecordingScopedVectorStore(List.of());
        FallbackVectorStore store = new FallbackVectorStore(primary, fallback);
        List<KnowledgeChunk> chunks = List.of(chunk("one", 0), chunk("two", 0));
        List<Vector> embeddings = List.of(
                new Vector(new double[]{1}), new Vector(new double[]{2}));

        store.writeBatch(chunks, embeddings);

        assertEquals(1, primary.batchWrites);
        assertEquals(1, fallback.batchWrites);
        assertTrue(store.flushAndVerify("generation-a", 2));
        assertEquals(1, primary.flushes);
    }

    private KnowledgeChunk chunk(String id, double score) {
        return new KnowledgeChunk(
                id, "doc", "source.md", 1, id + " content", score);
    }

    private static final class RecordingScopedVectorStore implements VectorStore {
        private final List<KnowledgeChunk> hits;
        private Set<String> activeChunkIds = Set.of();
        private int batchWrites;
        private int flushes;

        private RecordingScopedVectorStore(List<KnowledgeChunk> hits) {
            this.hits = hits;
        }

        @Override
        public void add(KnowledgeChunk chunk, Vector embedding) {
        }

        @Override
        public void writeBatch(List<KnowledgeChunk> chunks, List<Vector> embeddings) {
            batchWrites++;
        }

        @Override
        public boolean flushAndVerify(String generationId, int expectedCount) {
            flushes++;
            return true;
        }

        @Override
        public List<KnowledgeChunk> search(String question, Vector queryVector, int topK) {
            return hits;
        }

        @Override
        public List<KnowledgeChunk> search(String question,
                                           Vector queryVector,
                                           int topK,
                                           String ownerUserId,
                                           String kbId,
                                           Set<String> activeGenerationIds,
                                           Set<String> activeChunkIds) {
            this.activeChunkIds = activeChunkIds;
            return hits;
        }

        @Override
        public void deleteByDocumentId(String documentId) {
        }
    }
}
