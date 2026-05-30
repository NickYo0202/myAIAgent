package com.example.agentplatform.service.rag;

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

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class KnowledgeBase {
    private final Map<String, DocumentSummary> documents = new ConcurrentHashMap<>();
    private final Chunker chunker;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;
    private final DocumentCatalog documentCatalog;
    private final ChunkCatalog chunkCatalog;
    private final EvalCatalog evalCatalog;
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final Bm25Index bm25Index = new Bm25Index();
    private final int chunkSize;
    private final int chunkOverlap;
    private final double denseWeight;
    private final double bm25Weight;
    private final double minScore;
    private final RagRedisCache redisCache;
    private final int rrfK;
    private final boolean rerankerEnabled;
    private final String rerankerModel;
    private final int rerankerCandidateTopN;
    private final RagReranker reranker;

    public KnowledgeBase(Chunker chunker, EmbeddingModel embeddingModel, VectorStore vectorStore, DocumentCatalog documentCatalog, ChunkCatalog chunkCatalog, EvalCatalog evalCatalog, int chunkSize, int chunkOverlap, double denseWeight, double bm25Weight, double minScore, RagRedisCache redisCache) {
        this(chunker, embeddingModel, vectorStore, documentCatalog, chunkCatalog, evalCatalog, chunkSize, chunkOverlap, denseWeight, bm25Weight, minScore, redisCache, 60, false, "", 40, new NoopRagReranker());
    }

    public KnowledgeBase(Chunker chunker, EmbeddingModel embeddingModel, VectorStore vectorStore, DocumentCatalog documentCatalog, ChunkCatalog chunkCatalog, EvalCatalog evalCatalog, int chunkSize, int chunkOverlap, double denseWeight, double bm25Weight, double minScore, RagRedisCache redisCache, int rrfK, boolean rerankerEnabled, String rerankerModel, int rerankerCandidateTopN, RagReranker reranker) {
        this.chunker = chunker;
        this.embeddingModel = embeddingModel;
        this.vectorStore = vectorStore;
        this.documentCatalog = documentCatalog;
        this.chunkCatalog = chunkCatalog;
        this.evalCatalog = evalCatalog;
        this.chunkSize = Math.max(120, chunkSize);
        this.chunkOverlap = Math.max(0, Math.min(chunkOverlap, this.chunkSize / 2));
        this.denseWeight = denseWeight;
        this.bm25Weight = bm25Weight;
        this.minScore = minScore;
        this.redisCache = redisCache;
        this.rrfK = Math.max(1, rrfK);
        this.rerankerEnabled = rerankerEnabled;
        this.rerankerModel = rerankerModel == null ? "" : rerankerModel.trim();
        this.rerankerCandidateTopN = Math.max(1, rerankerCandidateTopN);
        this.reranker = reranker == null ? new NoopRagReranker() : reranker;
        restoreDocuments();
        restoreChunks();
        bm25Index.rebuild(chunks.values());
    }

    public DocumentIngestResult ingest(DocumentSource source) {
        List<ChunkDraft> drafts = chunker.split(source, chunkSize, chunkOverlap);
        List<String> chunkIds = new ArrayList<>();
        for (int i = 0; i < drafts.size(); i++) {
            ChunkDraft draft = drafts.get(i);
            String chunkId = UUID.randomUUID().toString();
            KnowledgeChunk chunk = new KnowledgeChunk(
                    chunkId,
                    source.id(),
                    "default",
                    source.name(),
                    draft.title(),
                    draft.section(),
                    draft.page(),
                    i + 1,
                    draft.content(),
                    draft.tags(),
                    draft.tokenCount(),
                    draft.metadata(),
                    chunkId,
                    "",
                    0.0
            );
            vectorStore.add(chunk, embeddingModel.embed(draft.content()));
            chunks.put(chunkId, chunk);
            chunkIds.add(chunkId);
        }
        documents.put(source.id(), new DocumentSummary(source.id(), source.name(), source.contentType(), drafts.size(), source.createTime()));
        bm25Index.rebuild(chunks.values());
        persistDocuments();
        persistChunks();
        redisCache.incrementKbVersion("default");
        return new DocumentIngestResult(source.id(), source.name(), drafts.size(), chunkIds);
    }

    public List<ChunkHit> retrieve(RetrieveRequest request) {
        String query = expandQuery(firstNotBlank(request.rewrittenQuery(), request.originalQuery()));
        int vectorTopN = positiveOrDefault(request.vectorTopN(), 20);
        int keywordTopN = positiveOrDefault(request.keywordTopN(), 20);
        int finalTopK = Math.min(positiveOrDefault(request.finalTopK(), 5), 12);
        if (query.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        String kbId = firstNotBlank(request.kbId(), "default");
        RagRetrieveCacheConfig cacheConfig = RagRetrieveCacheConfig.rrf(rrfK, rerankerEnabled, rerankerModel);
        Optional<List<ChunkHit>> cached = redisCache.getRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, cacheConfig);
        if (cached.isPresent()) {
            return cached.get();
        }
        List<ChunkHit> rrfHits = new RrfFusion(rrfK).fuse(search(query, vectorTopN), bm25Search(query, keywordTopN));
        List<ChunkHit> hits = new RagRerankSupport().rerankOrFallback(query, rrfHits, rerankerEnabled, rerankerCandidateTopN, reranker).stream()
                .limit(finalTopK)
                .toList();
        redisCache.putRetrieve(kbId, query, vectorTopN, keywordTopN, finalTopK, hits, cacheConfig);
        return hits;
    }

    public List<ChunkHit> rerank(String query, List<ChunkHit> inputChunks, int finalTopK) {
        if (inputChunks == null || inputChunks.isEmpty()) {
            return List.of();
        }
        int limit = Math.min(positiveOrDefault(finalTopK, 5), inputChunks.size());
        return inputChunks.stream()
                .map(hit -> MutableChunkHit.from(hit.toKnowledgeChunk()).withScores(hit.vectorScore(), hit.keywordScore()).toHit(query, denseWeight, bm25Weight))
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(limit)
                .toList();
    }

    public RagEvaluationResult evaluate(RagEvaluationRequest request) {
        List<RagEvalQuestion> questions = request.questions() == null ? List.of() : request.questions();
        if (questions.isEmpty() && request.datasetId() != null && !request.datasetId().isBlank()) {
            questions = evalCatalog.questions(request.datasetId());
        }
        if (questions.isEmpty()) {
            return new RagEvaluationResult(0, 0, 0, 0, List.of());
        }
        int hitCount = 0;
        double recallSum = 0;
        double reciprocalRankSum = 0;
        List<RagEvaluationItem> items = new ArrayList<>();
        for (RagEvalQuestion question : questions) {
            RetrieveRequest retrieveRequest = new RetrieveRequest(null, request.kbId(), null, question.question(), question.question(), request.vectorTopN(), request.keywordTopN(), request.finalTopK());
            List<ChunkHit> hits = retrieve(retrieveRequest);
            Set<String> expected = new HashSet<>(question.expectedChunkIds() == null ? List.of() : question.expectedChunkIds());
            boolean hit = false;
            int firstRank = 0;
            int matched = 0;
            for (int i = 0; i < hits.size(); i++) {
                if (expected.contains(hits.get(i).chunkId())) {
                    matched++;
                    if (!hit) {
                        hit = true;
                        firstRank = i + 1;
                    }
                }
            }
            boolean keywordHit = expected.isEmpty() && question.answerKeywords() != null && !question.answerKeywords().isEmpty()
                    && hits.stream().anyMatch(result -> question.answerKeywords().stream().anyMatch(keyword -> result.content().contains(keyword)));
            if (hit || keywordHit) {
                hitCount++;
                reciprocalRankSum += firstRank == 0 ? 1.0 : 1.0 / firstRank;
            }
            double recall = expected.isEmpty() ? (keywordHit ? 1.0 : 0.0) : (double) matched / expected.size();
            recallSum += recall;
            items.add(new RagEvaluationItem(question.question(), hit || keywordHit, firstRank, recall, hits.stream().map(ChunkHit::chunkId).toList()));
        }
        int total = questions.size();
        return new RagEvaluationResult(total, (double) hitCount / total, recallSum / total, reciprocalRankSum / total, items);
    }

    public RagEvalDataset createDataset(RagEvalDatasetCreateRequest request) {
        return evalCatalog.createDataset(blankToDefault(request.kbId(), "default"), blankToDefault(request.name(), "未命名评测集"), blankToDefault(request.description(), ""), request.questions());
    }

    public List<RagEvalDataset> datasets() {
        return evalCatalog.datasets();
    }

    public List<RagEvalQuestion> datasetQuestions(String datasetId) {
        return evalCatalog.questions(datasetId);
    }

    public List<KnowledgeChunk> search(String question, int topK) {
        if (question == null || question.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return vectorStore.search(question, embeddingModel.embed(question), Math.max(topK * 5, topK))
                .stream()
                .map(chunk -> chunks.getOrDefault(chunk.id(), chunk).withScore(chunk.score()))
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .limit(topK)
                .toList();
    }

    public List<DocumentSummary> documents() {
        return documents.values().stream()
                .sorted(Comparator.comparing(DocumentSummary::createTime).reversed())
                .toList();
    }

    public List<KnowledgeChunk> allChunks() {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return chunks.values().stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList();
    }

    public DocumentDeleteResult delete(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("文档 ID 不能为空。");
        }
        DocumentSummary existing = documents.get(documentId);
        if (existing == null) {
            throw new IllegalArgumentException("文档不存在或已删除。");
        }
        vectorStore.deleteByDocumentId(documentId);
        documents.remove(documentId);
        chunks.entrySet().removeIf(entry -> entry.getValue().documentId().equals(documentId));
        bm25Index.rebuild(chunks.values());
        persistDocuments();
        persistChunks();
        redisCache.incrementKbVersion("default");
        return new DocumentDeleteResult(documentId, existing.name(), existing.chunkCount());
    }

    private List<ChunkHit> bm25Search(String query, int topK) {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return bm25Index.search(query, topK).stream()
                .map(hit -> hit.chunk().withScore(hit.score()))
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .map(chunk -> new ChunkHit(chunk.id(), chunk.documentId(), chunk.kbId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex(), 0, chunk.score(), chunk.score()))
                .toList();
    }

    private String expandQuery(String query) {
        if (query == null || query.isBlank()) {
            return "";
        }
        String expanded = query;
        if (query.contains("电话") || query.contains("联系") || query.contains("手机")) {
            expanded += " 电话 手机 联系方式 邮箱";
        }
        if (query.contains("项目") || query.contains("经历") || query.contains("做过")) {
            expanded += " 项目经历 核心职责 技术栈 工作经历";
        }
        if (query.contains("技术") || query.contains("熟悉") || query.contains("会哪些") || query.contains("能力")) {
            expanded += " 专业技能 技术栈 熟悉 掌握 开发框架";
        }
        if (query.contains("后端") || query.contains("开发经验")) {
            expanded += " JAVA开发 后端开发 SpringBoot Springcloud 微服务";
        }
        return expanded;
    }

    private String firstNotBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? "" : second.trim();
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private int positiveOrDefault(Integer value, int fallback) {
        return value == null || value <= 0 ? fallback : value;
    }

    private int positiveOrDefault(int value, int fallback) {
        return value <= 0 ? fallback : value;
    }

    private void restoreDocuments() {
        documentCatalog.load().forEach(summary -> documents.put(summary.documentId(), summary));
    }

    private void restoreChunks() {
        chunkCatalog.load().forEach(chunk -> chunks.put(chunk.id(), chunk));
    }

    private void persistDocuments() {
        documentCatalog.save(documents());
    }

    private void persistChunks() {
        chunkCatalog.save(chunks.values().stream()
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList());
    }
}
