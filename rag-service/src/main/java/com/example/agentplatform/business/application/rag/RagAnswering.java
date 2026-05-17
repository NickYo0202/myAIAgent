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

/**
 * RAG 答案生成器。确定性简历问题先在 fallbackAnswer 中处理；llm 模式下优先 DeepSeek，
 * 失败再降级 Qwen，最后仍回到可解释的抽取式答案。
 */
class RagAnswerGenerator {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String deepSeekApiKey = env("DEEPSEEK_API_KEY");
    private final String deepSeekBaseUrl = envOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com");
    private final String deepSeekModel = envOrDefault("DEEPSEEK_MODEL", "deepseek-chat");
    private final String qwenApiKey = env("QWEN_API_KEY");
    private final String qwenBaseUrl = envOrDefault("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1");
    private final String qwenModel = envOrDefault("QWEN_MODEL", "qwen3.6-plus");
    private final String answerMode;

    RagAnswerGenerator(String answerMode) {
        this.answerMode = answerMode == null || answerMode.isBlank() ? "llm" : answerMode.trim();
    }

    String generate(String question, List<KnowledgeChunk> sources) {
        if (!"llm".equalsIgnoreCase(answerMode)) {
            return fallbackAnswer(question, sources);
        }
        String prompt = buildPrompt(question, sources);
        if (!deepSeekApiKey.isBlank()) {
            Optional<String> answer = callChatCompletion(deepSeekBaseUrl, deepSeekApiKey, deepSeekModel, prompt);
            if (answer.isPresent()) {
                return answer.get();
            }
        }
        if (!qwenApiKey.isBlank()) {
            Optional<String> answer = callChatCompletion(qwenBaseUrl, qwenApiKey, qwenModel, prompt);
            if (answer.isPresent()) {
                return answer.get();
            }
        }
        return fallbackAnswer(question, sources);
    }

    private String buildPrompt(String question, List<KnowledgeChunk> sources) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业知识库 RAG 助手。只能基于给定资料回答；如果资料不足，明确说明不足。回答必须包含引用来源，格式如 [source:chunkIndex]。\n\n");
        prompt.append("问题：").append(question).append("\n\n资料：\n");
        for (KnowledgeChunk source : sources) {
            prompt.append("[").append(source.source()).append(":").append(source.chunkIndex()).append("] ")
                    .append(source.content()).append("\n\n");
        }
        return prompt.toString();
    }

    private Optional<String> callChatCompletion(String baseUrl, String apiKey, String model, String prompt) {
        Map<String, Object> body = Map.of(
                "model", model,
                "stream", false,
                "messages", List.of(
                        Map.of("role", "system", "content", "你是严谨的企业知识库问答助手。"),
                        Map.of("role", "user", "content", prompt)
                )
        );
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(baseUrl) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object choices = payload.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
                Object message = first.get("message");
                if (message instanceof Map<?, ?> messageMap) {
                    Object content = messageMap.get("content");
                    if (content instanceof String text && !text.isBlank()) {
                        return Optional.of(text.trim());
                    }
                }
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private String fallbackAnswer(String question, List<KnowledgeChunk> sources) {
        if (sources == null || sources.isEmpty()) {
            return "根据当前知识库资料，暂未查询到相关信息。";
        }
        ResumeAnswerIntent intent = ResumeAnswerIntent.detect(question);
        Optional<String> deterministicAnswer = deterministicAnswer(intent, sources);
        if (deterministicAnswer.isPresent()) {
            return deterministicAnswer.get();
        }
        List<AnswerSnippet> snippets = selectAnswerSnippets(question, intent, sources);
        if (snippets.isEmpty()) {
            return "根据当前知识库资料，暂未查询到足够相关的信息。";
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料：\n");
        int index = 1;
        for (AnswerSnippet snippet : snippets) {
            answer.append(index++).append(". ").append(trim(snippet.text(), 180)).append("\n")
                    .append("来源：").append(snippet.source()).append(" #").append(snippet.chunkIndex()).append("\n");
        }
        return answer.toString();
    }

    private Optional<String> deterministicAnswer(ResumeAnswerIntent intent, List<KnowledgeChunk> sources) {
        ResumeStructure structure = ResumeStructureExtractor.extract(sources);
        return switch (intent) {
            case LATEST_PROJECT -> latestProjectAnswer(structure.projects());
            case LIST_PROJECTS -> projectListAnswer(structure.projects());
            case COUNT_PROJECTS -> projectCountAnswer(structure.projects());
            case COUNT_WORK_EXPERIENCE -> workExperienceCountAnswer(structure.workExperiences());
            default -> Optional.empty();
        };
    }

    private Optional<String> latestProjectAnswer(List<ResumeProject> projects) {
        return projects.stream()
                .max(Comparator.comparing(ResumeProject::end).thenComparing(ResumeProject::start))
                .map(project -> "根据当前知识库资料：\n1. 最新项目是 " + project.display() + "\n来源：" + project.source() + " #" + project.chunkIndex() + "\n");
    }

    private Optional<String> projectListAnswer(List<ResumeProject> projects) {
        if (projects.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料，共找到 ").append(projects.size()).append(" 个项目：\n");
        int index = 1;
        for (ResumeProject project : projects) {
            answer.append(index++).append(". ").append(project.display()).append("\n")
                    .append("来源：").append(project.source()).append(" #").append(project.chunkIndex()).append("\n");
        }
        return Optional.of(answer.toString());
    }

    private Optional<String> projectCountAnswer(List<ResumeProject> projects) {
        if (projects.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料，共找到 ").append(projects.size()).append(" 个项目。\n");
        int index = 1;
        for (ResumeProject project : projects) {
            answer.append(index++).append(". ").append(project.name()).append(" ").append(project.period()).append("\n")
                    .append("来源：").append(project.source()).append(" #").append(project.chunkIndex()).append("\n");
        }
        return Optional.of(answer.toString());
    }

    private Optional<String> workExperienceCountAnswer(List<WorkExperience> workExperiences) {
        if (workExperiences.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder answer = new StringBuilder("根据当前知识库资料，共找到 ").append(workExperiences.size()).append(" 段工作经历：\n");
        int index = 1;
        for (WorkExperience work : workExperiences) {
            answer.append(index++).append(". ").append(work.display()).append("\n")
                    .append("来源：").append(work.source()).append(" #").append(work.chunkIndex()).append("\n");
        }
        return Optional.of(answer.toString());
    }

    private List<AnswerSnippet> selectAnswerSnippets(String question, ResumeAnswerIntent intent, List<KnowledgeChunk> sources) {
        Set<String> terms = answerTerms(question);
        boolean contactQuestion = intent == ResumeAnswerIntent.CONTACT_INFO;
        boolean projectQuestion = intent.isProjectIntent();
        if (projectQuestion) {
            List<AnswerSnippet> projectSnippets = selectProjectSnippets(sources);
            if (!projectSnippets.isEmpty()) {
                return projectSnippets;
            }
        }
        return sources.stream()
                .flatMap(source -> splitEvidenceLines(source.content()).stream()
                        .map(line -> new AnswerSnippet(source.source(), source.chunkIndex(), cleanLine(line), scoreLine(line, terms, contactQuestion, projectQuestion))))
                .filter(snippet -> snippet.score() > 0 && !snippet.text().isBlank() && !isWeakHeading(snippet.text()))
                .sorted(Comparator.comparingDouble(AnswerSnippet::score).reversed())
                .limit(contactQuestion ? 2 : 4)
                .toList();
    }

    private List<AnswerSnippet> selectProjectSnippets(List<KnowledgeChunk> sources) {
        ResumeStructure structure = ResumeStructureExtractor.extract(sources);
        List<ResumeProject> projects = structure.projects();
        if (projects.isEmpty()) {
            return List.of();
        }
        List<AnswerSnippet> snippets = new ArrayList<>();
        for (ResumeProject project : projects) {
            snippets.add(new AnswerSnippet(project.source(), project.chunkIndex(), project.display(), 30 - snippets.size()));
            if (snippets.size() >= 5) {
                return snippets;
            }
        }
        return snippets;
    }

    private boolean looksLikeProjectTitle(String line, boolean afterProjectHeading) {
        if (line == null || line.isBlank() || isWeakHeading(line)) {
            return false;
        }
        boolean hasProjectDate = Pattern.compile("\\d{4}\\.\\d{2}\\s*-\\s*\\d{4}\\.\\d{2}").matcher(line).find();
        if (!hasProjectDate) {
            return false;
        }
        if (line.contains("大学") || line.contains("JAVA开发") || line.contains("公司")) {
            return false;
        }
        return afterProjectHeading || containsAny(line, "系统", "平台", "Market", "DaaS", "AI", "服务");
    }

    private boolean isWeakHeading(String line) {
        String value = line == null ? "" : line.trim();
        return Set.of("项目经历", "核心职责", "核心职责:", "专业技能", "工作经历", "教育经历", "技术栈", "技术栈:").contains(value);
    }

    private Set<String> answerTerms(String question) {
        Set<String> terms = new LinkedHashSet<>(KeywordTerms.extract(question));
        if (containsAny(question, "电话", "手机", "联系", "邮箱")) {
            terms.addAll(List.of("电话", "手机", "联系", "联系方式", "邮箱"));
        }
        if (containsAny(question, "项目", "经历", "做过")) {
            terms.addAll(List.of("项目经历", "项目", "技术栈", "核心职责", "工作经历"));
        }
        if (containsAny(question, "技术", "熟悉", "会哪些", "能力")) {
            terms.addAll(List.of("专业技能", "技术栈", "熟悉", "熟练", "掌握", "开发框架"));
        }
        if (containsAny(question, "后端", "开发经验")) {
            terms.addAll(List.of("JAVA开发", "后端开发", "SpringBoot", "Springcloud", "微服务"));
        }
        return terms;
    }

    private List<String> splitEvidenceLines(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String rawLine : content.split("\\R+")) {
            String line = rawLine.trim();
            if (line.isBlank()) {
                continue;
            }
            if (line.length() <= 220) {
                lines.add(line);
                continue;
            }
            Arrays.stream(line.split("(?<=[。；;])"))
                    .map(String::trim)
                    .filter(part -> !part.isBlank())
                    .forEach(lines::add);
        }
        return lines;
    }

    private double scoreLine(String line, Set<String> terms, boolean contactQuestion, boolean projectQuestion) {
        String normalized = line.toLowerCase(Locale.ROOT);
        String compact = normalized.replaceAll("\\s+", "");
        double score = 0;
        for (String term : terms) {
            String normalizedTerm = term.toLowerCase(Locale.ROOT);
            if (normalized.contains(normalizedTerm) || compact.contains(normalizedTerm.replaceAll("\\s+", ""))) {
                score += Math.min(4, Math.max(1, normalizedTerm.length() / 2.0));
            }
        }
        if (contactQuestion && containsAny(line, "电话", "手机", "邮箱", "@")) {
            score += 20;
        }
        if (projectQuestion && containsAny(line, "项目经历", "技术栈", "核心职责", "系统", "平台")) {
            score += 8;
        }
        return score;
    }

    private boolean containsAny(String value, String... needles) {
        if (value == null) {
            return false;
        }
        return Arrays.stream(needles).anyMatch(value::contains);
    }

    private String cleanLine(String line) {
        return line == null ? "" : line.replaceAll("\\s+", " ").trim();
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private String normalizeBaseUrl(String baseUrl) {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    private String env(String name) {
        return Optional.ofNullable(System.getenv(name)).orElse("").trim();
    }

    private String envOrDefault(String name, String fallback) {
        String value = env(name);
        return value.isBlank() ? fallback : value;
    }
}

record AnswerSnippet(String source, int chunkIndex, String text, double score) {
}

record ResumeStructure(List<ResumeProject> projects, List<WorkExperience> workExperiences) {
}

record ResumeProject(String name, java.time.YearMonth start, java.time.YearMonth end, String techStack, String source, int chunkIndex) {
    String display() {
        String base = name + " " + period();
        return techStack == null || techStack.isBlank() ? base : base + "；" + techStack;
    }

    String period() {
        return format(start) + " - " + format(end);
    }

    private String format(java.time.YearMonth value) {
        return value == null ? "" : String.format(Locale.ROOT, "%04d.%02d", value.getYear(), value.getMonthValue());
    }
}

record WorkExperience(String company, String role, java.time.YearMonth start, java.time.YearMonth end, String source, int chunkIndex) {
    String display() {
        return company + (role.isBlank() ? "" : "-" + role) + " " + format(start) + " - " + format(end);
    }

    private String format(java.time.YearMonth value) {
        return value == null ? "" : String.format(Locale.ROOT, "%04d.%02d", value.getYear(), value.getMonthValue());
    }
}

class ResumeStructureExtractor {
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

enum ResumeAnswerIntent {
    LATEST_PROJECT,
    LIST_PROJECTS,
    COUNT_PROJECTS,
    COUNT_WORK_EXPERIENCE,
    CONTACT_INFO,
    SKILL_SUMMARY,
    GENERIC_KB_ANSWER;

    static ResumeAnswerIntent detect(String question) {
        String text = question == null ? "" : question.trim();
        if (containsAny(text, "电话", "手机", "联系方式", "联系", "邮箱")) {
            return CONTACT_INFO;
        }
        if (containsAny(text, "最新", "最近") && containsAny(text, "项目")) {
            return LATEST_PROJECT;
        }
        if (containsAny(text, "几个项目", "多少个项目", "项目数量")) {
            return COUNT_PROJECTS;
        }
        if (containsAny(text, "几段工作经历", "几段经历", "多少段工作", "几家公司", "工作经历数量")) {
            return COUNT_WORK_EXPERIENCE;
        }
        if (containsAny(text, "有哪些项目", "项目有哪些", "做过哪些项目", "项目经历")) {
            return LIST_PROJECTS;
        }
        if (containsAny(text, "会哪些技术", "熟悉什么", "专业技能", "技术能力", "技能")) {
            return SKILL_SUMMARY;
        }
        return GENERIC_KB_ANSWER;
    }

    boolean isProjectIntent() {
        return this == LATEST_PROJECT || this == LIST_PROJECTS || this == COUNT_PROJECTS;
    }

    private static boolean containsAny(String value, String... needles) {
        return Arrays.stream(needles).anyMatch(value::contains);
    }
}

class ContextCompressor {
    CompressedContext compress(String query, List<ChunkHit> chunks) {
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

/**
 * Grounding 使用保守规则校验：必须有来源引用，并且回答词元要和来源内容有最低重合度。
 * 这不是语义级事实验证，但可以拦住无来源或明显脱离上下文的回答。
 */
class GroundingChecker {
    GroundingCheckResult check(GroundingCheckRequest request) {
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
