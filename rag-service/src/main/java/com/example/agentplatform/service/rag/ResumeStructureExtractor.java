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

public class ResumeStructureExtractor {
    private static final Pattern DATE_RANGE = Pattern.compile("(\\d{4})\\.(\\d{2})\\s*-\\s*(\\d{4})\\.(\\d{2})");

    static ResumeStructure extract(List<KnowledgeChunk> sources) {
        if (sources == null || sources.isEmpty()) {
            return new ResumeStructure(List.of(), List.of());
        }
        Map<String, ResumeProject> projects = new LinkedHashMap<>();
        Map<String, WorkExperience> workExperiences = new LinkedHashMap<>();
        sources.stream()
                .sorted(Comparator.comparingInt(KnowledgeChunk::chunkIndex))
                .forEach(source -> extractSource(source, projects, workExperiences));
        return new ResumeStructure(new ArrayList<>(projects.values()), new ArrayList<>(workExperiences.values()));
    }

    private static void extractSource(KnowledgeChunk source, Map<String, ResumeProject> projects, Map<String, WorkExperience> workExperiences) {
        List<String> lines = splitLines(source.content());
        boolean inProjects = "项目经历".equals(source.section());
        boolean inWork = "工作经历".equals(source.section()) || "实习经历".equals(source.section());
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.equals("工作经历")) {
                inWork = true;
                inProjects = false;
                continue;
            }
            if (line.equals("专业技能")) {
                inWork = false;
                continue;
            }
            if (line.equals("项目经历")) {
                inProjects = true;
                inWork = false;
                continue;
            }
            if (inWork) {
                Optional<WorkExperience> work = parseWorkExperience(line, source);
                work.ifPresent(item -> workExperiences.putIfAbsent(item.display(), item));
            }
            if (inProjects) {
                Optional<ResumeProject> project = parseProject(line, i + 1 < lines.size() ? lines.get(i + 1) : "", source);
                project.ifPresent(item -> projects.putIfAbsent(item.name() + item.start() + item.end(), item));
            }
        }
    }

    private static Optional<ResumeProject> parseProject(String line, String nextLine, KnowledgeChunk source) {
        var matcher = DATE_RANGE.matcher(line);
        if (!matcher.find() || isNonProjectDateLine(line)) {
            return Optional.empty();
        }
        String name = clean(line.substring(0, matcher.start()));
        if (name.isBlank()) {
            return Optional.empty();
        }
        String techStack = nextLine.startsWith("技术栈") ? clean(nextLine) : "";
        return Optional.of(new ResumeProject(name, yearMonth(matcher.group(1), matcher.group(2)), yearMonth(matcher.group(3), matcher.group(4)), techStack, source.source(), source.chunkIndex()));
    }

    private static Optional<WorkExperience> parseWorkExperience(String line, KnowledgeChunk source) {
        var matcher = DATE_RANGE.matcher(line);
        if (!matcher.find() || line.contains("大学")) {
            return Optional.empty();
        }
        String prefix = clean(line.substring(0, matcher.start()));
        if (prefix.isBlank()) {
            return Optional.empty();
        }
        String[] parts = prefix.split("-", 2);
        String company = clean(parts[0]);
        String role = parts.length > 1 ? clean(parts[1]) : "";
        if (company.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new WorkExperience(company, role, yearMonth(matcher.group(1), matcher.group(2)), yearMonth(matcher.group(3), matcher.group(4)), source.source(), source.chunkIndex()));
    }

    private static boolean isNonProjectDateLine(String line) {
        return line.contains("大学") || line.contains("JAVA开发") || line.contains("公司");
    }

    private static java.time.YearMonth yearMonth(String year, String month) {
        return java.time.YearMonth.of(Integer.parseInt(year), Integer.parseInt(month));
    }

    private static List<String> splitLines(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        return Arrays.stream(content.split("\\R+"))
                .map(ResumeStructureExtractor::clean)
                .filter(line -> !line.isBlank())
                .toList();
    }

    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }
}
