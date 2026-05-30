package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.domain.rag.KnowledgeChunk;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class RrfFusion {
    private final int rrfK;

    public RrfFusion(int rrfK) {
        this.rrfK = Math.max(1, rrfK);
    }

    public List<ChunkHit> fuse(List<KnowledgeChunk> denseChunks, List<ChunkHit> bm25Hits) {
        List<KnowledgeChunk> dense = denseChunks == null ? List.of() : denseChunks;
        List<ChunkHit> bm25 = bm25Hits == null ? List.of() : bm25Hits;
        Map<String, RrfCandidate> merged = new LinkedHashMap<>();
        for (int i = 0; i < dense.size(); i++) {
            KnowledgeChunk chunk = dense.get(i);
            RrfCandidate candidate = merged.computeIfAbsent(chunk.id(), id -> RrfCandidate.from(chunk));
            candidate.denseHit = true;
            candidate.vectorScore = normalizeScore(chunk.score());
            candidate.rrfScore += score(i + 1);
        }
        for (int i = 0; i < bm25.size(); i++) {
            ChunkHit hit = bm25.get(i);
            RrfCandidate candidate = merged.computeIfAbsent(hit.chunkId(), id -> RrfCandidate.from(hit.toKnowledgeChunk()));
            candidate.bm25Hit = true;
            candidate.keywordScore = Math.max(candidate.keywordScore, hit.keywordScore());
            candidate.rrfScore += score(i + 1);
        }
        return merged.values().stream()
                .filter(candidate -> candidate.denseHit || candidate.bm25Hit)
                .map(RrfCandidate::toHit)
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .toList();
    }

    private double score(int rank) {
        return 1.0 / (rrfK + rank);
    }

    private double normalizeScore(double score) {
        if (Double.isNaN(score) || Double.isInfinite(score)) {
            return 0;
        }
        return Math.max(0, Math.min(1, score));
    }

    private static final class RrfCandidate {
        private final String chunkId;
        private final String docId;
        private final String kbId;
        private final String content;
        private final String source;
        private final String section;
        private final int page;
        private final int chunkIndex;
        private double vectorScore;
        private double keywordScore;
        private double rrfScore;
        private boolean denseHit;
        private boolean bm25Hit;

        private RrfCandidate(String chunkId, String docId, String kbId, String content, String source, String section, int page, int chunkIndex) {
            this.chunkId = chunkId;
            this.docId = docId;
            this.kbId = kbId;
            this.content = content;
            this.source = source;
            this.section = section;
            this.page = page;
            this.chunkIndex = chunkIndex;
        }

        private static RrfCandidate from(KnowledgeChunk chunk) {
            return new RrfCandidate(chunk.id(), chunk.documentId(), chunk.kbId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex());
        }

        private ChunkHit toHit() {
            return new ChunkHit(chunkId, docId, kbId, content, source, section, page, chunkIndex, vectorScore, keywordScore, rrfScore);
        }
    }
}
