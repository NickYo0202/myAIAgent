package com.example.agentplatform.util.rag.chunk;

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

public class Chunker {
    public List<ChunkDraft> split(DocumentSource source, int targetTokens, int overlapTokens) {
        if (source.content() == null || source.content().isBlank()) {
            return List.of();
        }
        // 简历类文档优先按 section 和条目切片，避免“项目经历/工作经历/技能”混在一个大 chunk 里导致回答同质化。
        List<ChunkDraft> structured = structuredSplit(source, targetTokens, overlapTokens);
        if (!structured.isEmpty()) {
            return structured;
        }
        return splitText(source.content(), source.name(), "正文", targetTokens, overlapTokens).stream()
                .map(text -> draft(source.name(), "正文", text, List.of("generic"), Map.of("strategy", "window")))
                .toList();
    }

    public List<String> split(String content, int targetTokens, int overlapTokens) {
        return splitText(content, "", "正文", targetTokens, overlapTokens);
    }

    private List<ChunkDraft> structuredSplit(DocumentSource source, int targetTokens, int overlapTokens) {
        List<SectionBlock> sections = sections(source.content());
        if (sections.size() <= 1 && "正文".equals(sections.get(0).section())) {
            return List.of();
        }
        List<ChunkDraft> result = new ArrayList<>();
        for (SectionBlock section : sections) {
            if (section.content().isBlank()) {
                continue;
            }
            if (isResumeItemSection(section.section())) {
                List<String> items = resumeItems(section.content());
                if (!items.isEmpty()) {
                    for (String item : items) {
                        result.add(draft(source.name(), section.section(), item, tagsFor(section.section()), Map.of("strategy", "resume-section")));
                    }
                    continue;
                }
            }
            for (String text : splitText(section.content(), source.name(), section.section(), targetTokens, overlapTokens)) {
                result.add(draft(source.name(), section.section(), text, tagsFor(section.section()), Map.of("strategy", "section-window")));
            }
        }
        return result;
    }

    private List<SectionBlock> sections(String content) {
        List<SectionBlock> result = new ArrayList<>();
        String currentSection = "正文";
        StringBuilder current = new StringBuilder();
        for (String rawLine : content.replace('\r', '\n').split("\\R+")) {
            String line = rawLine.trim();
            if (line.isBlank()) {
                continue;
            }
            if (isHeading(line)) {
                if (!current.toString().isBlank()) {
                    result.add(new SectionBlock(currentSection, current.toString().trim()));
                    current = new StringBuilder();
                }
                currentSection = normalizeHeading(line);
            } else {
                current.append(line).append('\n');
            }
        }
        if (!current.toString().isBlank()) {
            result.add(new SectionBlock(currentSection, current.toString().trim()));
        }
        return result.isEmpty() ? List.of(new SectionBlock("正文", content)) : result;
    }

    private List<String> resumeItems(String content) {
        List<String> items = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Pattern dateRange = Pattern.compile("\\d{4}\\.\\d{2}\\s*-\\s*\\d{4}\\.\\d{2}");
        for (String rawLine : content.split("\\R+")) {
            String line = rawLine.trim();
            if (line.isBlank()) {
                continue;
            }
            boolean startsItem = dateRange.matcher(line).find();
            if (startsItem && !current.toString().isBlank()) {
                items.add(current.toString().trim());
                current = new StringBuilder();
            }
            current.append(line).append('\n');
        }
        if (!current.toString().isBlank()) {
            items.add(current.toString().trim());
        }
        return items.stream().filter(item -> estimateTokens(item) >= 4).toList();
    }

    private List<String> splitText(String content, String title, String section, int targetTokens, int overlapTokens) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        List<String> sentences = sentences(content.replace('\r', '\n'));
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int currentTokens = 0;
        for (String sentence : sentences) {
            int tokens = estimateTokens(sentence);
            if (currentTokens > 0 && currentTokens + tokens > targetTokens) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(tailOverlap(current.toString(), overlapTokens));
                currentTokens = estimateTokens(current.toString());
            }
            current.append(sentence).append('\n');
            currentTokens += tokens;
        }
        if (!current.toString().isBlank()) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    private ChunkDraft draft(String title, String section, String content, List<String> tags, Map<String, Object> metadata) {
        return new ChunkDraft(title, section, 0, content, tags, estimateTokens(content), metadata);
    }

    private boolean isHeading(String line) {
        String value = line == null ? "" : line.trim();
        if (value.isBlank() || value.length() > 24 || Pattern.compile("\\d{4}\\.\\d{2}").matcher(value).find()) {
            return false;
        }
        if (value.matches("^#{1,6}\\s+.+") || value.matches("^[一二三四五六七八九十]+[、.]\\s*.+")) {
            return true;
        }
        String normalized = normalizeHeading(value);
        return Set.of("个人信息", "联系方式", "教育经历", "专业技能", "技能", "工作经历", "项目经历", "实习经历", "证书", "正文").contains(normalized);
    }

    private String normalizeHeading(String line) {
        String value = line.replaceAll("^#{1,6}\\s+", "").replaceAll("^[一二三四五六七八九十]+[、.]\\s*", "").replaceAll("[:：]$", "").trim();
        if (value.matches("^(联系|联系方式|电话|邮箱)$")) return "联系方式";
        if (value.matches("^(项目|项目经历|项目经验)$")) return "项目经历";
        if (value.matches("^(工作|工作经历|工作经验|实习经历)$")) return value.contains("实习") ? "实习经历" : "工作经历";
        if (value.matches("^(专业技能|技能|技术能力)$")) return "专业技能";
        if (value.matches("^(教育|教育经历|教育背景)$")) return "教育经历";
        if (value.matches("^(个人|个人信息|基本信息)$")) return "个人信息";
        return value;
    }

    private boolean isResumeItemSection(String section) {
        return Set.of("项目经历", "工作经历", "实习经历").contains(section);
    }

    private List<String> tagsFor(String section) {
        return switch (section) {
            case "项目经历" -> List.of("resume", "project");
            case "工作经历", "实习经历" -> List.of("resume", "work");
            case "专业技能" -> List.of("resume", "skill");
            case "联系方式", "个人信息" -> List.of("resume", "contact");
            default -> List.of("knowledge");
        };
    }

    private List<String> sentences(String content) {
        BreakIterator iterator = BreakIterator.getSentenceInstance(Locale.CHINA);
        iterator.setText(content);
        List<String> result = new ArrayList<>();
        int start = iterator.first();
        for (int end = iterator.next(); end != BreakIterator.DONE; start = end, end = iterator.next()) {
            String sentence = content.substring(start, end).trim();
            if (!sentence.isBlank()) {
                result.add(sentence);
            }
        }
        if (result.isEmpty()) {
            Arrays.stream(content.split("\\R+"))
                    .map(String::trim)
                    .filter(line -> !line.isBlank())
                    .forEach(result::add);
        }
        return result;
    }

    private String tailOverlap(String text, int overlapTokens) {
        List<String> tokens = Tokenizer.tokens(text);
        if (tokens.isEmpty()) {
            return "";
        }
        int from = Math.max(0, tokens.size() - overlapTokens);
        return String.join("", tokens.subList(from, tokens.size())) + "\n";
    }

    private int estimateTokens(String text) {
        return Math.max(1, Tokenizer.tokens(text).size());
    }
}
