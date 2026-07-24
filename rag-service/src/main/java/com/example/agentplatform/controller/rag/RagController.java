package com.example.agentplatform.controller.rag;

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.common.auth.CurrentUserContext;
import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.domain.rag.CompressedContext;
import com.example.agentplatform.domain.rag.DocumentDeleteResult;
import com.example.agentplatform.domain.rag.DocumentSummary;
import com.example.agentplatform.domain.rag.IngestJobAccepted;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.RagEvalDataset;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvaluationResult;
import com.example.agentplatform.domain.rag.RagEvalRun;
import com.example.agentplatform.domain.rag.RagEvalRunComparison;
import com.example.agentplatform.domain.rag.RagEvalRunItem;
import com.example.agentplatform.domain.rag.RagEvalTrend;
import com.example.agentplatform.service.rag.ContextCompressor;
import com.example.agentplatform.service.rag.DocumentIngestionService;
import com.example.agentplatform.service.rag.KnowledgeSnapshotRefresher;
import com.example.agentplatform.service.rag.KnowledgeBase;
import com.example.agentplatform.service.rag.RagAnswerGenerator;
import com.example.agentplatform.service.rag.RagRuntime;
import com.example.agentplatform.service.rag.RagEvalDatasetParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/rag")
public class RagController {
    private final RagRuntime runtime;
    private final DocumentIngestionService ingestionService;
    private final KnowledgeSnapshotRefresher snapshotRefresher;
    private final String promptServiceBaseUrl;
    private final ContextCompressor contextCompressor = new ContextCompressor();
    private final RagEvalDatasetParser evalDatasetParser = new RagEvalDatasetParser();

    public RagController(RagRuntime runtime,
                         DocumentIngestionService ingestionService,
                         KnowledgeSnapshotRefresher snapshotRefresher,
                         @Value("${rag.prompt-service.base-url:}") String promptServiceBaseUrl) {
        this.runtime = runtime;
        this.ingestionService = ingestionService;
        this.snapshotRefresher = snapshotRefresher;
        this.promptServiceBaseUrl = promptServiceBaseUrl == null ? "" : promptServiceBaseUrl.trim();
    }

    @GetMapping("/documents")
    public ApiResponse<List<DocumentSummary>> documents() {
        return ApiResponse.success(ingestionService.documents(currentUserId()));
    }

    @PostMapping("/documents")
    public ResponseEntity<ApiResponse<IngestJobAccepted>> ingest(@RequestBody DocumentIngestRequest request) {
        String name = request.name() == null || request.name().isBlank() ? "manual-note.md" : request.name().trim();
        String content = request.content() == null ? "" : request.content();
        if (content.isBlank()) {
            throw new IllegalArgumentException("文档内容不能为空。");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        IngestJobAccepted accepted = ingestionService.accept(
                currentUserId(), "default", name, "text/markdown",
                new ByteArrayInputStream(bytes), bytes.length);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(accepted));
    }

    @PostMapping("/documents/upload")
    public ResponseEntity<ApiResponse<IngestJobAccepted>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "kbId", defaultValue = "default") String kbId) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空。");
        }
        IngestJobAccepted accepted = ingestionService.accept(
                currentUserId(), kbId, file.getOriginalFilename(), file.getContentType(),
                file.getInputStream(), file.getSize());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(accepted));
    }

    @GetMapping("/ingest-jobs/{jobId}")
    public ApiResponse<IngestJobView> ingestJob(@PathVariable("jobId") String jobId) {
        return ApiResponse.success(ingestionService.job(currentUserId(), jobId)
                .orElseThrow(() -> new IllegalArgumentException("导入任务不存在或无权访问。")));
    }

    @PostMapping("/documents/{documentId}/reindex")
    public ResponseEntity<ApiResponse<IngestJobAccepted>> reindex(
            @PathVariable("documentId") String documentId) {
        IngestJobAccepted accepted = ingestionService.reindex(currentUserId(), documentId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(accepted));
    }

    @DeleteMapping("/documents/{documentId}")
    public ApiResponse<DocumentDeleteResult> deleteDocument(
            @PathVariable("documentId") String documentId) {
        DocumentDeleteResult result = ingestionService.delete(currentUserId(), documentId);
        snapshotRefresher.refreshIfChanged(currentUserId());
        return ApiResponse.success(result);
    }

    @PostMapping("/retrieve")
    public ApiResponse<List<ChunkHit>> retrieve(@RequestBody RetrieveRequest request) {
        snapshotRefresher.refreshIfChanged(currentUserId());
        return ApiResponse.success(knowledgeBase().retrieve(currentUserId(), request));
    }

    @PostMapping("/rerank")
    public ApiResponse<List<ChunkHit>> rerank(@RequestBody RerankRequest request) {
        return ApiResponse.success(knowledgeBase().rerank(request.query(), request.chunks(), request.finalTopK()));
    }

    @PostMapping("/compress")
    public ApiResponse<CompressedContext> compress(@RequestBody CompressRequest request) {
        return ApiResponse.success(contextCompressor.compress(request.query(), request.chunks()));
    }

    @PostMapping("/query")
    public ApiResponse<RagAnswerResponse> query(@RequestBody RagQuery request,
                                                @RequestHeader(value = "Authorization", required = false) String authorizationHeader) {
        String question = request.question() == null ? "" : request.question().trim();
        if (question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空。");
        }
        int topK = request.topK() > 0 ? request.topK() : 5;
        snapshotRefresher.refreshIfChanged(currentUserId());
        List<ChunkHit> hits = knowledgeBase().retrieve(currentUserId(), new RetrieveRequest(null, "default", null, question, question, topK * 4, topK * 4, topK));
        List<KnowledgeChunk> sources = knowledgeBase().answerContext(hits);
        String answer = new RagAnswerGenerator(runtime.answerMode(), promptServiceBaseUrl).generate(question, sources, authorizationHeader);
        return ApiResponse.success(new RagAnswerResponse(answer, hits.stream().map(RagSourceView::from).toList()));
    }

    @GetMapping("/chunks")
    public ApiResponse<List<KnowledgeChunk>> chunks() {
        snapshotRefresher.refreshIfChanged(currentUserId());
        return ApiResponse.success(knowledgeBase().allChunks(currentUserId()));
    }

    @PostMapping("/evaluate")
    public ApiResponse<RagEvaluationResult> evaluate(@RequestBody RagEvaluationRequest request) {
        return ApiResponse.success(knowledgeBase().evaluate(currentUserId(), request));
    }

    @PostMapping("/eval/datasets")
    public ApiResponse<RagEvalDataset> createDataset(@RequestBody RagEvalDatasetCreateRequest request) {
        return ApiResponse.success(knowledgeBase().createDataset(currentUserId(), request));
    }

    @GetMapping("/eval/datasets")
    public ApiResponse<List<RagEvalDataset>> datasets() {
        return ApiResponse.success(knowledgeBase().datasets(currentUserId()));
    }

    @GetMapping("/eval/datasets/{datasetId}/questions")
    public ApiResponse<List<RagEvalQuestion>> datasetQuestions(@PathVariable String datasetId) {
        return ApiResponse.success(knowledgeBase().datasetQuestions(currentUserId(), datasetId));
    }

    @PostMapping("/eval/datasets/{datasetId}/questions")
    public ApiResponse<RagEvalQuestion> addDatasetQuestion(@PathVariable String datasetId,
                                                           @RequestBody RagEvalQuestion question) {
        return ApiResponse.success(knowledgeBase().addDatasetQuestion(currentUserId(), datasetId, question));
    }

    @PutMapping("/eval/datasets/{datasetId}/questions/{questionId}")
    public ApiResponse<RagEvalQuestion> updateDatasetQuestion(@PathVariable String datasetId,
                                                              @PathVariable String questionId,
                                                              @RequestBody RagEvalQuestion question) {
        return ApiResponse.success(knowledgeBase().updateDatasetQuestion(currentUserId(), datasetId, questionId, question));
    }

    @DeleteMapping("/eval/datasets/{datasetId}/questions/{questionId}")
    public ApiResponse<Void> deleteDatasetQuestion(@PathVariable String datasetId,
                                                   @PathVariable String questionId) {
        knowledgeBase().deleteDatasetQuestion(currentUserId(), datasetId, questionId);
        return ApiResponse.success(null);
    }

    @PostMapping("/eval/datasets/upload")
    public ApiResponse<RagEvalDataset> uploadDataset(@RequestParam("file") MultipartFile file,
                                                     @RequestParam(value = "kbId", defaultValue = "default") String kbId,
                                                     @RequestParam(value = "name", required = false) String name,
                                                     @RequestParam(value = "description", required = false) String description) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("评测集文件不能为空。");
        }
        List<RagEvalQuestion> questions = evalDatasetParser.parse(file.getOriginalFilename(), file.getBytes());
        if (questions.isEmpty()) {
            throw new IllegalArgumentException("评测集没有有效问题。");
        }
        String datasetName = name == null || name.isBlank() ? file.getOriginalFilename() : name;
        return ApiResponse.success(knowledgeBase().createDataset(currentUserId(), new RagEvalDatasetCreateRequest(kbId, datasetName, description == null ? "" : description, questions)));
    }

    @PostMapping("/eval/runs")
    public ApiResponse<RagEvalRun> createEvalRun(@RequestBody RagEvalRunRequest request) {
        return ApiResponse.success(knowledgeBase().createEvaluationRun(currentUserId(), request));
    }

    @GetMapping("/eval/runs")
    public ApiResponse<List<RagEvalRun>> evalRuns() {
        return ApiResponse.success(knowledgeBase().evaluationRuns(currentUserId()));
    }

    @GetMapping("/eval/runs/compare")
    public ApiResponse<RagEvalRunComparison> compareEvalRuns(@RequestParam String leftRunId,
                                                             @RequestParam String rightRunId) {
        return ApiResponse.success(knowledgeBase().compareEvaluationRuns(currentUserId(), leftRunId, rightRunId));
    }

    @GetMapping("/eval/trends")
    public ApiResponse<RagEvalTrend> evalTrends(@RequestParam(value = "datasetId", required = false) String datasetId,
                                                @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return ApiResponse.success(knowledgeBase().evaluationTrends(currentUserId(), datasetId, limit));
    }

    @GetMapping("/eval/runs/{runId}")
    public ApiResponse<RagEvalRun> evalRun(@PathVariable String runId) {
        return ApiResponse.success(knowledgeBase().evaluationRun(currentUserId(), runId).orElseThrow(() -> new IllegalArgumentException("评测运行不存在。")));
    }

    @GetMapping("/eval/runs/{runId}/items")
    public ApiResponse<List<RagEvalRunItem>> evalRunItems(@PathVariable String runId) {
        return ApiResponse.success(knowledgeBase().evaluationRunItems(currentUserId(), runId));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ApiResponse<Void> badRequest(RuntimeException exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> error(Exception exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    private KnowledgeBase knowledgeBase() {
        return runtime.knowledgeBase();
    }

    private String currentUserId() {
        return CurrentUserContext.requireCurrentUser().userId();
    }

    public record RagAnswerResponse(String answer, List<RagSourceView> sources) {
    }

    public record RagSourceView(String chunkId, String docId, String kbId, String source, int chunkIndex, String content, double score, double vectorScore, double keywordScore) {
        static RagSourceView from(ChunkHit hit) {
            return new RagSourceView(hit.chunkId(), hit.docId(), hit.kbId(), hit.source(), hit.chunkIndex(), hit.content(), hit.rerankScore(), hit.vectorScore(), hit.keywordScore());
        }
    }
}

@RestController
@RequestMapping("/api/admin/rag")
class RagAdminController {
    private final RagRuntime runtime;

    RagAdminController(RagRuntime runtime) {
        this.runtime = runtime;
    }

    @GetMapping("/documents")
    public ApiResponse<List<DocumentSummary>> documents() {
        return ApiResponse.success(runtime.knowledgeBase().documents());
    }

    @GetMapping("/eval/runs")
    public ApiResponse<List<RagEvalRun>> evalRuns() {
        return ApiResponse.success(runtime.knowledgeBase().evaluationRuns());
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ApiResponse<Void> badRequest(RuntimeException exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> error(Exception exception) {
        return ApiResponse.failure(exception.getMessage());
    }
}
