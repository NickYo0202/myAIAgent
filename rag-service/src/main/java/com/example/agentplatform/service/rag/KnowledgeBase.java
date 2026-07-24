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
    private static final String LEGACY_USER = "legacy-user";
    private static final String PRIVATE_VISIBILITY = "PRIVATE";
    private final Map<String, DocumentSummary> documents = new ConcurrentHashMap<>();
    private final Chunker chunker;
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;
    private final DocumentCatalog documentCatalog;
    private final ChunkCatalog chunkCatalog;
    private final EvalCatalog evalCatalog;
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final Bm25Index bm25Index = new Bm25Index();
    private volatile Map<String, Bm25Index> scopedBm25Indexes = Map.of();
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
        rebuildBm25();
    }

    public DocumentIngestResult ingest(DocumentSource source) {
        return ingest(source, LEGACY_USER);
    }

    public DocumentIngestResult ingest(DocumentSource source, String ownerUserId) {
        String owner = normalizeOwner(ownerUserId);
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
                    0.0,
                    owner,
                    PRIVATE_VISIBILITY
            );
            vectorStore.add(chunk, embeddingModel.embed(draft.content()));
            chunks.put(chunkId, chunk);
            chunkIds.add(chunkId);
        }
        documents.put(source.id(), new DocumentSummary(source.id(), source.name(), source.contentType(), drafts.size(), source.createTime(), owner, PRIVATE_VISIBILITY));
        rebuildBm25();
        persistDocuments();
        persistChunks();
        redisCache.incrementKbVersion(scopedKbId(owner, "default"));
        return new DocumentIngestResult(source.id(), source.name(), drafts.size(), chunkIds);
    }

    public List<ChunkHit> retrieve(RetrieveRequest request) {
        return retrieve(LEGACY_USER, request);
    }

    public List<ChunkHit> retrieve(String ownerUserId, RetrieveRequest request) {
        String owner = normalizeOwner(ownerUserId);
        String query = expandQuery(firstNotBlank(request.rewrittenQuery(), request.originalQuery()));
        int vectorTopN = positiveOrDefault(request.vectorTopN(), 20);
        int keywordTopN = positiveOrDefault(request.keywordTopN(), 20);
        int finalTopK = Math.min(positiveOrDefault(request.finalTopK(), 5), 12);
        if (query.isBlank() || documents(owner).isEmpty()) {
            return List.of();
        }
        String kbId = firstNotBlank(request.kbId(), "default");
        String cacheKbId = redisCache.generationScopedKb(
                scopedKbId(owner, kbId), activeGenerationIds(owner));
        RagRetrieveCacheConfig cacheConfig = RagRetrieveCacheConfig.rrf(rrfK, rerankerEnabled, rerankerModel);
        Optional<List<ChunkHit>> cached = redisCache.getRetrieve(cacheKbId, query, vectorTopN, keywordTopN, finalTopK, cacheConfig);
        if (cached.isPresent()) {
            return cached.get();
        }
        List<ChunkHit> rrfHits = new RrfFusion(rrfK).fuse(
                search(owner, kbId, query, vectorTopN), bm25Search(owner, kbId, query, keywordTopN));
        List<ChunkHit> hits = new RagRerankSupport().rerankOrFallback(query, rrfHits, rerankerEnabled, rerankerCandidateTopN, reranker).stream()
                .limit(finalTopK)
                .toList();
        redisCache.putRetrieve(cacheKbId, query, vectorTopN, keywordTopN, finalTopK, hits, cacheConfig);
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
        return evaluate(LEGACY_USER, request);
    }

    public RagEvaluationResult evaluate(String ownerUserId, RagEvaluationRequest request) {
        String owner = normalizeOwner(ownerUserId);
        List<RagEvalQuestion> questions = request.questions() == null ? List.of() : request.questions();
        if (questions.isEmpty() && request.datasetId() != null && !request.datasetId().isBlank()) {
            questions = evalCatalog.questions(owner, request.datasetId());
        }
        if (questions.isEmpty()) {
            return new RagEvaluationResult(0, 0, 0, 0, List.of());
        }
        RagEvaluationScorer scorer = new RagEvaluationScorer();
        List<RagEvaluationItem> items = new ArrayList<>();
        for (RagEvalQuestion question : questions) {
            RetrieveRequest retrieveRequest = new RetrieveRequest(null, request.kbId(), null, question.question(), question.question(), request.vectorTopN(), request.keywordTopN(), request.finalTopK());
            List<ChunkHit> hits = retrieve(owner, retrieveRequest);
            String answer = evaluationAnswer(question, hits);
            items.add(scorer.score(question, hits, answer));
        }
        return summarizeEvaluation(items);
    }

    public RagEvalRun createEvaluationRun(RagEvalRunRequest request) {
        return createEvaluationRun(LEGACY_USER, request);
    }

    public RagEvalRun createEvaluationRun(String ownerUserId, RagEvalRunRequest request) {
        String owner = normalizeOwner(ownerUserId);
        String datasetId = blankToDefault(request.datasetId(), "");
        if (datasetId.isBlank()) {
            throw new IllegalArgumentException("评测集 ID 不能为空。");
        }
        String kbId = blankToDefault(request.kbId(), "default");
        List<RagEvalQuestion> questions = evalCatalog.questions(owner, datasetId);
        boolean formal = Boolean.TRUE.equals(request.formal());
        boolean sampleSizeWarning = questions.size() < 50;
        if (formal && sampleSizeWarning) {
            throw new IllegalArgumentException("正式评测要求评测集不少于 50 条样本。");
        }
        Map<String, Object> config = Map.of(
                "vectorTopN", positiveOrDefault(request.vectorTopN(), 20),
                "keywordTopN", positiveOrDefault(request.keywordTopN(), 20),
                "finalTopK", positiveOrDefault(request.finalTopK(), 5),
                "formal", formal,
                "sampleSizeWarning", sampleSizeWarning
        );
        RagEvalRun run = evalCatalog.createRun(owner, datasetId, kbId, blankToDefault(request.name(), "RAG 评测运行"), config);
        try {
            RagEvaluationRequest evaluationRequest = new RagEvaluationRequest(kbId, datasetId, request.vectorTopN(), request.keywordTopN(), request.finalTopK(), questions);
            RagEvaluationResult result = evaluate(owner, evaluationRequest).withSampleSizeWarning(sampleSizeWarning);
            List<RagEvalRunItem> runItems = new ArrayList<>();
            for (RagEvaluationItem item : result.items()) {
                RagEvalQuestion question = questions.stream()
                        .filter(candidate -> candidate.question().equals(item.question()))
                        .findFirst()
                        .orElse(new RagEvalQuestion(item.question(), List.of(), List.of()));
                List<ChunkHit> hits = retrieve(owner, new RetrieveRequest(null, kbId, null, item.question(), item.question(), request.vectorTopN(), request.keywordTopN(), request.finalTopK()));
                runItems.add(new RagEvalRunItem(
                        UUID.randomUUID().toString(),
                        run.runId(),
                        item.question(),
                        question.expectedAnswer(),
                        evaluationAnswer(question, hits),
                        item.returnedChunkIds(),
                        item.hit(),
                        item.firstRank(),
                        item.contextPrecision(),
                        item.contextRecall(),
                        item.answerRelevancy(),
                        item.faithfulness(),
                        item.hallucinated(),
                        item.refused(),
                        ""
                ));
            }
            evalCatalog.completeRun(run.runId(), result, runItems);
        } catch (RuntimeException exception) {
            evalCatalog.failRun(run.runId(), exception.getMessage());
            throw exception;
        }
        return evalCatalog.run(run.runId()).orElse(run);
    }

    public List<RagEvalRun> evaluationRuns() {
        return evalCatalog.runs();
    }

    public List<RagEvalRun> evaluationRuns(String ownerUserId) {
        return evalCatalog.runs(normalizeOwner(ownerUserId));
    }

    public Optional<RagEvalRun> evaluationRun(String runId) {
        return evalCatalog.run(runId);
    }

    public Optional<RagEvalRun> evaluationRun(String ownerUserId, String runId) {
        return evalCatalog.run(normalizeOwner(ownerUserId), runId);
    }

    public List<RagEvalRunItem> evaluationRunItems(String runId) {
        return evalCatalog.runItems(runId);
    }

    public List<RagEvalRunItem> evaluationRunItems(String ownerUserId, String runId) {
        return evalCatalog.runItems(normalizeOwner(ownerUserId), runId);
    }

    public RagEvalRunComparison compareEvaluationRuns(String leftRunId, String rightRunId) {
        return evalCatalog.compareRuns(leftRunId, rightRunId);
    }

    public RagEvalRunComparison compareEvaluationRuns(String ownerUserId, String leftRunId, String rightRunId) {
        return evalCatalog.compareRuns(normalizeOwner(ownerUserId), leftRunId, rightRunId);
    }

    public RagEvalTrend evaluationTrends(String datasetId, int limit) {
        return evalCatalog.trends(datasetId, limit);
    }

    public RagEvalTrend evaluationTrends(String ownerUserId, String datasetId, int limit) {
        return evalCatalog.trends(normalizeOwner(ownerUserId), datasetId, limit);
    }

    private RagEvaluationResult summarizeEvaluation(List<RagEvaluationItem> items) {
        int total = items.size();
        if (total == 0) {
            return new RagEvaluationResult(0, 0, 0, 0, List.of());
        }
        double hitRate = items.stream().filter(RagEvaluationItem::hit).count() / (double) total;
        double recall = items.stream().mapToDouble(RagEvaluationItem::recall).average().orElse(0.0);
        double mrr = items.stream().mapToDouble(item -> item.firstRank() > 0 ? 1.0 / item.firstRank() : 0.0).average().orElse(0.0);
        double contextPrecision = items.stream().mapToDouble(RagEvaluationItem::contextPrecision).average().orElse(0.0);
        double contextRecall = items.stream().mapToDouble(RagEvaluationItem::contextRecall).average().orElse(0.0);
        double answerRelevancy = items.stream().mapToDouble(RagEvaluationItem::answerRelevancy).average().orElse(0.0);
        double faithfulness = items.stream().mapToDouble(RagEvaluationItem::faithfulness).average().orElse(0.0);
        double hallucinationRate = items.stream().filter(RagEvaluationItem::hallucinated).count() / (double) total;
        double refusalRate = items.stream().filter(RagEvaluationItem::refused).count() / (double) total;
        return new RagEvaluationResult(total, hitRate, recall, mrr, items, contextPrecision, contextRecall, answerRelevancy, faithfulness, hallucinationRate, refusalRate);
    }

    private String evaluationAnswer(RagEvalQuestion question, List<ChunkHit> hits) {
        if (hits.isEmpty()) {
            return "不知道，知识库中没有检索到相关依据。";
        }
        List<KnowledgeChunk> sources = hits.stream().map(ChunkHit::toKnowledgeChunk).toList();
        return new RagAnswerGenerator("extractive").generate(question.question(), sources);
    }

    public RagEvalDataset createDataset(RagEvalDatasetCreateRequest request) {
        return evalCatalog.createDataset(blankToDefault(request.kbId(), "default"), blankToDefault(request.name(), "未命名评测集"), blankToDefault(request.description(), ""), request.questions());
    }

    public RagEvalDataset createDataset(String ownerUserId, RagEvalDatasetCreateRequest request) {
        return evalCatalog.createDataset(normalizeOwner(ownerUserId), blankToDefault(request.kbId(), "default"), blankToDefault(request.name(), "未命名评测集"), blankToDefault(request.description(), ""), request.questions());
    }

    public List<RagEvalDataset> datasets() {
        return evalCatalog.datasets();
    }

    public List<RagEvalDataset> datasets(String ownerUserId) {
        return evalCatalog.datasets(normalizeOwner(ownerUserId));
    }

    public List<RagEvalQuestion> datasetQuestions(String datasetId) {
        return evalCatalog.questions(datasetId);
    }

    public List<RagEvalQuestion> datasetQuestions(String ownerUserId, String datasetId) {
        return evalCatalog.questions(normalizeOwner(ownerUserId), datasetId);
    }

    public RagEvalQuestion addDatasetQuestion(String datasetId, RagEvalQuestion question) {
        return evalCatalog.addQuestion(datasetId, question);
    }

    public RagEvalQuestion addDatasetQuestion(String ownerUserId, String datasetId, RagEvalQuestion question) {
        return evalCatalog.addQuestion(normalizeOwner(ownerUserId), datasetId, question);
    }

    public RagEvalQuestion updateDatasetQuestion(String datasetId, String questionId, RagEvalQuestion question) {
        return evalCatalog.updateQuestion(datasetId, questionId, question);
    }

    public RagEvalQuestion updateDatasetQuestion(String ownerUserId, String datasetId, String questionId, RagEvalQuestion question) {
        return evalCatalog.updateQuestion(normalizeOwner(ownerUserId), datasetId, questionId, question);
    }

    public void deleteDatasetQuestion(String datasetId, String questionId) {
        evalCatalog.deleteQuestion(datasetId, questionId);
    }

    public void deleteDatasetQuestion(String ownerUserId, String datasetId, String questionId) {
        evalCatalog.deleteQuestion(normalizeOwner(ownerUserId), datasetId, questionId);
    }

    public List<KnowledgeChunk> search(String question, int topK) {
        return search(LEGACY_USER, question, topK);
    }

    public List<KnowledgeChunk> search(String ownerUserId, String question, int topK) {
        return search(ownerUserId, "default", question, topK);
    }

    private List<KnowledgeChunk> search(String ownerUserId, String kbId, String question, int topK) {
        if (question == null || question.isBlank() || documents.isEmpty()) {
            return List.of();
        }
        String owner = normalizeOwner(ownerUserId);
        Set<String> activeDocumentIds = activeDocumentIds(owner);
        Set<String> activeGenerations = activeGenerationIds(owner);
        Set<String> activeChunkIds = activeChildIds(owner, kbId);
        return vectorStore.search(
                        question, embeddingModel.embed(question), Math.max(topK * 5, topK),
                        owner, kbId, activeGenerations, activeChunkIds)
                .stream()
                .map(chunk -> chunks.getOrDefault(chunk.id(), chunk).withScore(chunk.score()))
                .filter(chunk -> chunks.containsKey(chunk.id()))
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .filter(chunk -> owner.equals(chunk.ownerUserId()))
                .filter(chunk -> kbId.equals(chunk.kbId()))
                .filter(chunk -> activeGenerations.contains(chunk.generationId()))
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .limit(topK)
                .toList();
    }

    public List<DocumentSummary> documents() {
        return documents.values().stream()
                .sorted(Comparator.comparing(DocumentSummary::createTime).reversed())
                .toList();
    }

    public List<DocumentSummary> documents(String ownerUserId) {
        String owner = normalizeOwner(ownerUserId);
        return documents.values().stream()
                .filter(document -> owner.equals(document.ownerUserId()))
                .sorted(Comparator.comparing(DocumentSummary::createTime).reversed())
                .toList();
    }

    public synchronized void replaceOwnerSnapshot(String ownerUserId,
                                                  List<DocumentSummary> ownerDocuments,
                                                  List<KnowledgeChunk> activeChunks) {
        String owner = normalizeOwner(ownerUserId);
        documents.entrySet().removeIf(entry -> owner.equals(entry.getValue().ownerUserId()));
        chunks.entrySet().removeIf(entry -> owner.equals(entry.getValue().ownerUserId()));
        if (ownerDocuments != null) {
            ownerDocuments.forEach(document -> documents.put(document.documentId(), document));
        }
        if (activeChunks != null) {
            activeChunks.forEach(chunk -> chunks.put(chunk.id(), chunk));
        }
        rebuildBm25();
    }

    EmbeddingModel embeddingModel() {
        return embeddingModel;
    }

    VectorStore vectorStore() {
        return vectorStore;
    }

    public List<KnowledgeChunk> allChunks() {
        Set<String> activeDocumentIds = new HashSet<>(documents.keySet());
        return chunks.values().stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList();
    }

    public List<KnowledgeChunk> allChunks(String ownerUserId) {
        Set<String> activeDocumentIds = activeDocumentIds(normalizeOwner(ownerUserId));
        return chunks.values().stream()
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .sorted(Comparator.comparing(KnowledgeChunk::source).thenComparingInt(KnowledgeChunk::chunkIndex))
                .toList();
    }

    public DocumentDeleteResult delete(String documentId) {
        return delete(LEGACY_USER, documentId);
    }

    public DocumentDeleteResult delete(String ownerUserId, String documentId) {
        String owner = normalizeOwner(ownerUserId);
        if (documentId == null || documentId.isBlank()) {
            throw new IllegalArgumentException("文档 ID 不能为空。");
        }
        DocumentSummary existing = documents.get(documentId);
        if (existing == null || !owner.equals(existing.ownerUserId())) {
            throw new IllegalArgumentException("文档不存在或已删除。");
        }
        vectorStore.deleteByDocumentId(documentId);
        documents.remove(documentId);
        chunks.entrySet().removeIf(entry -> entry.getValue().documentId().equals(documentId));
        rebuildBm25();
        persistDocuments();
        persistChunks();
        redisCache.incrementKbVersion(scopedKbId(owner, "default"));
        return new DocumentDeleteResult(documentId, existing.name(), existing.chunkCount());
    }

    private List<ChunkHit> bm25Search(String query, int topK) {
        return bm25Search(LEGACY_USER, "default", query, topK);
    }

    private List<ChunkHit> bm25Search(String ownerUserId, String query, int topK) {
        return bm25Search(ownerUserId, "default", query, topK);
    }

    private List<ChunkHit> bm25Search(String ownerUserId, String kbId, String query, int topK) {
        String owner = normalizeOwner(ownerUserId);
        Set<String> activeDocumentIds = activeDocumentIds(owner);
        Bm25Index index = scopedBm25Indexes.get(scopedKbId(owner, kbId));
        if (index == null) {
            return List.of();
        }
        return index.search(query, topK).stream()
                .map(hit -> hit.chunk().withScore(hit.score()))
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .filter(chunk -> owner.equals(chunk.ownerUserId()))
                .filter(chunk -> kbId.equals(chunk.kbId()))
                .filter(chunk -> activeDocumentIds.contains(chunk.documentId()))
                .map(chunk -> new ChunkHit(chunk.id(), chunk.documentId(), chunk.kbId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex(), 0, chunk.score(), chunk.score()))
                .toList();
    }

    private Set<String> activeDocumentIds(String ownerUserId) {
        Set<String> activeDocumentIds = new HashSet<>();
        documents.values().stream()
                .filter(document -> ownerUserId.equals(document.ownerUserId()))
                .forEach(document -> activeDocumentIds.add(document.documentId()));
        return activeDocumentIds;
    }

    private Set<String> activeGenerationIds(String ownerUserId) {
        return documents.values().stream()
                .filter(document -> ownerUserId.equals(document.ownerUserId()))
                .map(DocumentSummary::activeGenerationId)
                .filter(value -> value != null && !value.isBlank())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private Set<String> activeChildIds(String ownerUserId, String kbId) {
        return chunks.values().stream()
                .filter(chunk -> ownerUserId.equals(chunk.ownerUserId()))
                .filter(chunk -> kbId.equals(chunk.kbId()))
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .map(KnowledgeChunk::id)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private String normalizeOwner(String ownerUserId) {
        return ownerUserId == null || ownerUserId.isBlank() ? LEGACY_USER : ownerUserId.trim();
    }

    private String scopedKbId(String ownerUserId, String kbId) {
        return normalizeOwner(ownerUserId) + ":" + blankToDefault(kbId, "default");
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

    public List<KnowledgeChunk> answerContext(List<ChunkHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        List<KnowledgeChunk> result = new ArrayList<>();
        int totalTokens = 0;
        for (ChunkHit hit : hits) {
            KnowledgeChunk child = chunks.getOrDefault(hit.chunkId(), hit.toKnowledgeChunk());
            String context = contextFor(child);
            int remaining = 4000 - totalTokens;
            if (remaining <= 0) {
                break;
            }
            String bounded = takeTokens(context, remaining);
            result.add(new KnowledgeChunk(
                    child.id(), child.documentId(), child.kbId(), child.source(), child.title(), child.section(),
                    child.page(), child.chunkIndex(), bounded, child.tags(), Math.max(1, Tokenizer.tokens(bounded).size()),
                    child.metadata(), child.vectorId(), child.sparseVectorId(), child.score(), child.ownerUserId(),
                    child.visibility(), child.generationId(), child.chunkLevel(), child.parentChunkId(),
                    child.pageEnd(), child.sourceAnchor(), child.retrievalText(), child.parserVersion(),
                    child.chunkerVersion(), child.blockStart(), child.blockEnd()));
            totalTokens += Math.max(1, Tokenizer.tokens(bounded).size());
        }
        return result;
    }

    private String contextFor(KnowledgeChunk child) {
        if (child.parentChunkId().isBlank()) {
            return child.content();
        }
        KnowledgeChunk parent = chunks.get(child.parentChunkId());
        if (parent != null && parent.tokenCount() <= 1200) {
            return parent.content();
        }
        return chunks.values().stream()
                .filter(candidate -> candidate.parentChunkId().equals(child.parentChunkId()))
                .filter(candidate -> "CHILD".equals(candidate.chunkLevel()))
                .filter(candidate -> Math.abs(candidate.chunkIndex() - child.chunkIndex()) <= 1)
                .sorted(Comparator.comparingInt(KnowledgeChunk::chunkIndex))
                .map(KnowledgeChunk::content)
                .reduce((left, right) -> left + "\n" + right)
                .orElse(child.content());
    }

    private String takeTokens(String content, int maximumTokens) {
        if (Tokenizer.tokens(content).size() <= maximumTokens) {
            return content;
        }
        int low = 0;
        int high = content.length();
        int best = 0;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (Tokenizer.tokens(content.substring(0, middle)).size() <= maximumTokens) {
                best = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return content.substring(0, best);
    }

    private void rebuildBm25() {
        List<KnowledgeChunk> childChunks = chunks.values().stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .toList();
        bm25Index.rebuild(childChunks);
        Map<String, List<KnowledgeChunk>> grouped = new HashMap<>();
        for (KnowledgeChunk chunk : childChunks) {
            grouped.computeIfAbsent(scopedKbId(chunk.ownerUserId(), chunk.kbId()), ignored -> new ArrayList<>())
                    .add(chunk);
        }
        Map<String, Bm25Index> indexes = new HashMap<>();
        grouped.forEach((scope, values) -> {
            Bm25Index index = new Bm25Index();
            index.rebuild(values);
            indexes.put(scope, index);
        });
        scopedBm25Indexes = Map.copyOf(indexes);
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
