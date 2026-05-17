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

public class ContextCompressor {
    public CompressedContext compress(String query, List<ChunkHit> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return new CompressedContext("", List.of());
        }
        List<String> queryTokens = Tokenizer.tokens(query);
        List<ChunkHit> selected = chunks.stream()
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(5)
                .toList();
        StringBuilder context = new StringBuilder();
        for (ChunkHit chunk : selected) {
            String content = selectRelevantSentences(chunk.content(), queryTokens);
            context.append("来源：").append(chunk.source()).append(" #").append(chunk.chunkIndex()).append("\n")
                    .append(content).append("\n\n");
        }
        return new CompressedContext(context.toString().trim(), selected);
    }

    private String selectRelevantSentences(String content, List<String> queryTokens) {
        List<String> lines = Arrays.stream(content.split("(?<=[。！？!?\\n])"))
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .toList();
        if (lines.isEmpty()) {
            return trim(content, 600);
        }
        List<String> selected = lines.stream()
                .filter(line -> {
                    Set<String> lineTokens = new HashSet<>(Tokenizer.tokens(line));
                    return queryTokens.stream().anyMatch(lineTokens::contains);
                })
                .limit(4)
                .toList();
        return selected.isEmpty() ? trim(content, 600) : trim(String.join("\n", selected), 900);
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
