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

class Bm25Index {
    private final Map<String, KnowledgeChunk> chunks = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Integer>> termFrequency = new ConcurrentHashMap<>();
    private final Map<String, Integer> documentFrequency = new ConcurrentHashMap<>();
    private double averageLength = 1.0;

    void rebuild(Collection<KnowledgeChunk> sourceChunks) {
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

    List<ScoredChunk> search(String query, int topK) {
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

class SimpleReranker {
    List<ScoredChunk> rerank(String question, List<ScoredChunk> candidates) {
        Set<String> queryTokens = new HashSet<>(Tokenizer.tokens(question));
        return candidates.stream()
                .map(candidate -> {
                    Set<String> chunkTokens = new HashSet<>(Tokenizer.tokens(candidate.chunk().content()));
                    chunkTokens.retainAll(queryTokens);
                    double lexicalBoost = queryTokens.isEmpty() ? 0 : (double) chunkTokens.size() / queryTokens.size();
                    double finalScore = candidate.score() * 0.75 + lexicalBoost * 0.25;
                    return new ScoredChunk(candidate.chunk(), finalScore);
                })
                .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
                .toList();
    }
}

class MutableChunkHit {
    final String chunkId;
    final String docId;
    final String content;
    final String source;
    final String section;
    final int page;
    final int chunkIndex;
    double vectorScore;
    double keywordScore;

    private MutableChunkHit(String chunkId, String docId, String content, String source, String section, int page, int chunkIndex) {
        this.chunkId = chunkId;
        this.docId = docId;
        this.content = content;
        this.source = source;
        this.section = section;
        this.page = page;
        this.chunkIndex = chunkIndex;
    }

    static MutableChunkHit from(KnowledgeChunk chunk) {
        MutableChunkHit hit = new MutableChunkHit(chunk.id(), chunk.documentId(), chunk.content(), chunk.source(), chunk.section(), chunk.page(), chunk.chunkIndex());
        hit.vectorScore = chunk.score();
        return hit;
    }

    MutableChunkHit withScores(double vectorScore, double keywordScore) {
        this.vectorScore = vectorScore;
        this.keywordScore = keywordScore;
        return this;
    }

    ChunkHit toHit(String query, double denseWeight, double bm25Weight) {
        double overlap = lexicalOverlap(query, content);
        double totalWeight = Math.max(0.01, denseWeight + bm25Weight + 0.10);
        double combinedScore = (vectorScore * denseWeight + keywordScore * bm25Weight + overlap * 0.10) / totalWeight;
        double rerankScore = Math.min(1.0, Math.max(keywordScore, combinedScore));
        return new ChunkHit(chunkId, docId, "default", content, source, section, page, chunkIndex, vectorScore, keywordScore, rerankScore);
    }

    private double lexicalOverlap(String query, String content) {
        Set<String> queryTokens = new HashSet<>(Tokenizer.tokens(query));
        if (queryTokens.isEmpty()) {
            return 0;
        }
        Set<String> contentTokens = new HashSet<>(Tokenizer.tokens(content));
        long matches = queryTokens.stream().filter(contentTokens::contains).count();
        return (double) matches / queryTokens.size();
    }
}

class KeywordTerms {
    private static final Pattern TERM = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9_]{2,}");
    private static final Set<String> STOP_TERMS = Set.of("这个", "那个", "什么", "怎么", "如何", "问题", "一下", "还有", "可以", "多少", "哪些", "他的", "她的", "它的");

    static List<String> extract(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        var matcher = TERM.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String term = matcher.group().trim();
            if (!term.isBlank() && !isStopTerm(term)) {
                terms.add(term);
                if (containsHan(term)) {
                    terms.addAll(chineseNgrams(term));
                }
            }
        }
        return terms.stream().distinct().toList();
    }

    private static boolean isStopTerm(String term) {
        return STOP_TERMS.contains(term);
    }

    private static boolean containsHan(String term) {
        return term.codePoints().anyMatch(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
    }

    private static List<String> chineseNgrams(String term) {
        List<String> chars = term.codePoints()
                .mapToObj(codePoint -> new String(Character.toChars(codePoint)))
                .toList();
        if (chars.size() < 2) {
            return List.of();
        }
        List<String> grams = new ArrayList<>();
        for (int size = 2; size <= Math.min(4, chars.size()); size++) {
            for (int i = 0; i + size <= chars.size(); i++) {
                String gram = String.join("", chars.subList(i, i + size));
                if (!isStopTerm(gram)) {
                    grams.add(gram);
                }
            }
        }
        return grams;
    }
}

class Tokenizer {
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]|[A-Za-z0-9_]+|[\\p{Punct}]");

    static List<String> tokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        var matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group().trim();
            if (!token.isBlank() && !isPunctuation(token)) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private static boolean isPunctuation(String token) {
        return token.length() == 1 && Pattern.matches("\\p{Punct}", token);
    }
}

record IndexedChunk(KnowledgeChunk chunk, Vector embedding) {
}

record ScoredChunk(KnowledgeChunk chunk, double score) {
}

