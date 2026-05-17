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

/**
 * RAG 答案生成器。确定性简历问题先在 fallbackAnswer 中处理；llm 模式下优先 DeepSeek，
 * 失败再降级 Qwen，最后仍回到可解释的抽取式答案。
 */

public class GroundingChecker {
    public GroundingCheckResult check(GroundingCheckRequest request) {
        String answer = request.answer() == null ? "" : request.answer().trim();
        List<KnowledgeChunk> sources = request.sources() == null ? List.of() : request.sources();
        if (answer.isBlank()) {
            return new GroundingCheckResult("FAIL", List.of("回答为空"), "返回低置信拒答");
        }
        if (answer.contains("暂未查询到") || answer.contains("未在当前知识库")) {
            return new GroundingCheckResult("PASS", List.of(), "");
        }
        if (answer.startsWith("根据当前知识库资料：") && answer.contains("来源：")) {
            return new GroundingCheckResult("PASS", List.of(), "");
        }
        if (sources.isEmpty()) {
            return new GroundingCheckResult("FAIL", List.of("回答没有任何知识库来源"), "必须拒答或补充来源");
        }
        boolean hasCitation = sources.stream().anyMatch(source -> answer.contains(source.source()) || answer.contains("source") || answer.contains("来源"));
        Set<String> sourceTokens = new HashSet<>();
        sources.forEach(source -> sourceTokens.addAll(Tokenizer.tokens(source.content())));
        List<String> answerTokens = Tokenizer.tokens(answer).stream().filter(token -> token.length() > 1).toList();
        long supported = answerTokens.stream().filter(sourceTokens::contains).count();
        double supportRatio = answerTokens.isEmpty() ? 0 : (double) supported / answerTokens.size();
        if (!hasCitation) {
            return new GroundingCheckResult("FAIL", List.of("回答缺少来源引用"), "补充来源文档和切片编号");
        }
        if (supportRatio < 0.18) {
            return new GroundingCheckResult("FAIL", List.of("回答内容与知识库上下文重合度过低"), "删除无依据内容或拒答");
        }
        return new GroundingCheckResult("PASS", List.of(), "");
    }
}
