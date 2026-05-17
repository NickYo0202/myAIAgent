package com.example.agentplatform.util.rag.bm25;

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

public class Bm25Index {
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Integer>> termFrequency = new ConcurrentHashMap<>();
    private final Map<String, Integer> documentFrequency = new ConcurrentHashMap<>();
    private double averageLength = 1.0;

    public void rebuild(Collection<KnowledgeChunk> sourceChunks) {
        chunks.clear();
        termFrequency.clear();
        documentFrequency.clear();
        int totalLength = 0;
        for (KnowledgeChunk chunk : sourceChunks) {
            chunks.put(chunk.id(), chunk);
            Map<String, Integer> tf = frequencies(terms(chunk.content()));
            termFrequency.put(chunk.id(), tf);
            totalLength += tf.values().stream().mapToInt(Integer::intValue).sum();
            tf.keySet().forEach(term -> documentFrequency.merge(term, 1, Integer::sum));
        }
        averageLength = chunks.isEmpty() ? 1.0 : Math.max(1.0, (double) totalLength / chunks.size());
    }

    public List<ScoredChunk> search(String query, int topK) {
        List<String> queryTerms = terms(query);
        if (queryTerms.isEmpty() || chunks.isEmpty()) {
            return List.of();
        }
        double max = 0;
        List<ScoredChunk> raw = new ArrayList<>();
        for (KnowledgeChunk chunk : chunks.values()) {
            double score = score(queryTerms, chunk.id());
            if (score > 0) {
                max = Math.max(max, score);
                raw.add(new ScoredChunk(chunk, score));
            }
        }
        double normalizer = max <= 0 ? 1 : max;
        return raw.stream()
                .map(hit -> new ScoredChunk(hit.chunk(), Math.min(1.0, hit.score() / normalizer)))
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .limit(topK)
                .toList();
    }

    private double score(List<String> queryTerms, String chunkId) {
        Map<String, Integer> tf = termFrequency.getOrDefault(chunkId, Map.of());
        int docLength = Math.max(1, tf.values().stream().mapToInt(Integer::intValue).sum());
        double score = 0;
        double k1 = 1.5;
        double b = 0.75;
        int totalDocs = Math.max(1, chunks.size());
        for (String term : queryTerms) {
            int frequency = tf.getOrDefault(term, 0);
            if (frequency == 0) {
                continue;
            }
            int df = documentFrequency.getOrDefault(term, 0);
            double idf = Math.log(1 + (totalDocs - df + 0.5) / (df + 0.5));
            double denominator = frequency + k1 * (1 - b + b * docLength / averageLength);
            score += idf * frequency * (k1 + 1) / denominator;
        }
        return score;
    }

    private Map<String, Integer> frequencies(List<String> terms) {
        Map<String, Integer> result = new HashMap<>();
        for (String term : terms) {
            result.merge(term, 1, Integer::sum);
        }
        return result;
    }

    private List<String> terms(String text) {
        List<String> result = new ArrayList<>(Tokenizer.tokens(text));
        result.addAll(KeywordTerms.extract(text));
        return result.stream().filter(term -> term.length() > 0).distinct().toList();
    }
}
