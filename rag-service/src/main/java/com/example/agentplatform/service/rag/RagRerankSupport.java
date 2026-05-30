package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.domain.rag.RerankResult;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class RagRerankSupport {
    public List<ChunkHit> rerankOrFallback(String query, List<ChunkHit> rrfHits, boolean enabled, int candidateTopN, RagReranker reranker) {
        if (!enabled || rrfHits == null || rrfHits.isEmpty() || reranker == null) {
            return rrfHits == null ? List.of() : rrfHits;
        }
        List<ChunkHit> candidates = rrfHits.stream()
                .limit(Math.max(1, candidateTopN))
                .toList();
        try {
            List<RerankResult> results = reranker.rerank(query, candidates.stream().map(ChunkHit::content).toList());
            if (results == null || results.isEmpty()) {
                return rrfHits;
            }
            Set<Integer> seen = new HashSet<>();
            List<ChunkHit> reranked = new ArrayList<>();
            for (RerankResult result : results) {
                int index = result.index();
                if (index < 0 || index >= candidates.size() || !seen.add(index)) {
                    continue;
                }
                ChunkHit hit = candidates.get(index);
                reranked.add(new ChunkHit(hit.chunkId(), hit.docId(), hit.kbId(), hit.content(), hit.source(), hit.section(), hit.page(), hit.chunkIndex(), hit.vectorScore(), hit.keywordScore(), result.score()));
            }
            for (int i = 0; i < candidates.size(); i++) {
                if (!seen.contains(i)) {
                    reranked.add(candidates.get(i));
                }
            }
            if (rrfHits.size() > candidates.size()) {
                reranked.addAll(rrfHits.subList(candidates.size(), rrfHits.size()));
            }
            return reranked.isEmpty() ? rrfHits : reranked;
        } catch (Exception ignored) {
            return rrfHits;
        }
    }
}
