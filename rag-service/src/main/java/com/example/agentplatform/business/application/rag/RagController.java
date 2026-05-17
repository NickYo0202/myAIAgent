package com.example.agentplatform.business.application.rag;

import com.example.agentplatform.common.web.ApiResponse;
import com.example.agentplatform.common.redis.AgentRedisKeys;
import com.example.agentplatform.common.redis.AgentRedisProperties;
import com.example.agentplatform.common.redis.AgentRedisTtl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.text.BreakIterator;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/rag")
class RagController {
    private final DocumentParser documentParser = new DocumentParser();
    private final KnowledgeBase knowledgeBase;
    private final RagAnswerGenerator answerGenerator;

    RagController(RagRuntime ragRuntime) {
        this.knowledgeBase = ragRuntime.knowledgeBase();
        this.answerGenerator = new RagAnswerGenerator(ragRuntime.answerMode());
    }

    @PostMapping("/documents")
    ApiResponse<DocumentIngestResult> ingestText(@RequestBody DocumentIngestRequest request) {
        DocumentSource source = new DocumentSource(
                UUID.randomUUID().toString(),
                blankToDefault(request.name(), "manual-input.md"),
                "text/plain",
                blankToDefault(request.content(), ""),
                Instant.now()
        );
        return ApiResponse.success(knowledgeBase.ingest(source));
    }

    @PostMapping(value = "/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResponse<DocumentIngestResult> upload(@RequestPart("file") MultipartFile file) throws IOException {
        DocumentSource source = documentParser.parse(file);
        return ApiResponse.success(knowledgeBase.ingest(source));
    }

    @GetMapping("/documents")
    ApiResponse<List<DocumentSummary>> documents() {
        return ApiResponse.success(knowledgeBase.documents());
    }

    @PostMapping("/retrieve")
    ApiResponse<List<ChunkHit>> retrieve(@RequestBody RetrieveRequest request) {
        return ApiResponse.success(knowledgeBase.retrieve(request));
    }

    @PostMapping("/rerank")
    ApiResponse<List<ChunkHit>> rerank(@RequestBody RerankRequest request) {
        return ApiResponse.success(knowledgeBase.rerank(request.query(), request.chunks(), request.finalTopK()));
    }

    @PostMapping("/compress")
    ApiResponse<CompressedContext> compress(@RequestBody CompressRequest request) {
        return ApiResponse.success(new ContextCompressor().compress(request.query(), request.chunks()));
    }

    @PostMapping("/evaluate")
    ApiResponse<RagEvaluationResult> evaluate(@RequestBody RagEvaluationRequest request) {
        return ApiResponse.success(knowledgeBase.evaluate(request));
    }

    @PostMapping("/eval/datasets")
    ApiResponse<RagEvalDataset> createDataset(@RequestBody RagEvalDatasetCreateRequest request) {
        return ApiResponse.success(knowledgeBase.createDataset(request));
    }

    @GetMapping("/eval/datasets")
    ApiResponse<List<RagEvalDataset>> datasets() {
        return ApiResponse.success(knowledgeBase.datasets());
    }

    @GetMapping("/eval/datasets/{datasetId}/questions")
    ApiResponse<List<RagEvalQuestion>> datasetQuestions(@PathVariable("datasetId") String datasetId) {
        return ApiResponse.success(knowledgeBase.datasetQuestions(datasetId));
    }

    @DeleteMapping("/documents/{documentId}")
    ApiResponse<DocumentDeleteResult> deleteDocument(@PathVariable("documentId") String documentId) {
        return ApiResponse.success(knowledgeBase.delete(documentId));
    }

    @PostMapping("/query")
    ApiResponse<RagAnswer> query(@RequestBody RagQuery request) {
        int topK = request.topK() <= 0 ? 5 : Math.min(request.topK(), 12);
        RetrieveRequest retrieveRequest = new RetrieveRequest(null, "default", null, request.question(), request.question(), 20, 20, topK);
        List<ChunkHit> hits = knowledgeBase.retrieve(retrieveRequest);
        ResumeAnswerIntent intent = ResumeAnswerIntent.detect(request.question());
        List<KnowledgeChunk> sources = intent == ResumeAnswerIntent.GENERIC_KB_ANSWER
                ? hits.stream().map(ChunkHit::toKnowledgeChunk).toList()
                : knowledgeBase.allChunks();
        String answer = hits.isEmpty() && intent == ResumeAnswerIntent.GENERIC_KB_ANSWER
                ? "根据当前知识库资料，暂未查询到足够相关的信息。"
                : answerGenerator.generate(request.question(), sources);
        GroundingCheckResult grounding = new GroundingChecker().check(new GroundingCheckRequest(request.question(), answer, sources));
        if (!"PASS".equals(grounding.result())) {
            answer = "根据当前知识库资料，暂未查询到相关信息。";
            sources = List.of();
        }
        return ApiResponse.success(new RagAnswer(answer, sources));
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ApiResponse<Void> badRequest(IllegalArgumentException exception) {
        return ApiResponse.failure(exception.getMessage());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ApiResponse<Void> uploadTooLarge(MaxUploadSizeExceededException exception) {
        return ApiResponse.failure("文件过大，请上传 50MB 以内的 PDF、DOCX、TXT 或 Markdown 文件。");
    }

    @ExceptionHandler(IOException.class)
    ApiResponse<Void> parseFailure(IOException exception) {
        return ApiResponse.failure("文件解析失败，请确认文件未加密、未损坏，并且包含可提取文本。");
    }
}

@RestController
@RequestMapping("/api/answer")
class AnswerGroundingController {
    @PostMapping("/grounding-check")
    ApiResponse<GroundingCheckResult> check(@RequestBody GroundingCheckRequest request) {
        return ApiResponse.success(new GroundingChecker().check(request));
    }
}

