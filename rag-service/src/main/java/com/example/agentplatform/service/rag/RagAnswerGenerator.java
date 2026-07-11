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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.time.Duration;

import java.util.*;

import java.util.regex.Pattern;

/**
 * RAG 答案生成器。确定性简历问题先在 fallbackAnswer 中处理；llm 模式下优先 DeepSeek，
 * 失败再降级 Qwen，最后仍回到可解释的抽取式答案。
 */

public class RagAnswerGenerator {
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String deepSeekApiKey = env("DEEPSEEK_API_KEY");
    private final String deepSeekBaseUrl = envOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com");
    private final String deepSeekModel = envOrDefault("DEEPSEEK_MODEL", "deepseek-chat");
    private final String qwenApiKey = env("QWEN_API_KEY");
    private final String qwenBaseUrl = envOrDefault("QWEN_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1");
    private final String qwenModel = envOrDefault("QWEN_MODEL", "qwen3.6-plus");
    private final String promptServiceBaseUrl;
    private final String answerMode;

    public RagAnswerGenerator(String answerMode) {
        this(answerMode, envValue("PROMPT_SERVICE_BASE_URL"));
    }

    public RagAnswerGenerator(String answerMode, String promptServiceBaseUrl) {
        this.answerMode = answerMode == null || answerMode.isBlank() ? "llm" : answerMode.trim();
        this.promptServiceBaseUrl = promptServiceBaseUrl == null ? "" : promptServiceBaseUrl.trim();
    }

    public String generate(String question, List<KnowledgeChunk> sources) {
        return generate(question, sources, "");
    }

    public String generate(String question, List<KnowledgeChunk> sources, String authorizationHeader) {
        if (!"llm".equalsIgnoreCase(answerMode)) {
            return fallbackAnswer(question, sources);
        }
        String prompt = ragPrompt(question, sources, authorizationHeader);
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

    String ragPrompt(String question, List<KnowledgeChunk> sources) {
        return ragPrompt(question, sources, "");
    }

    String ragPrompt(String question, List<KnowledgeChunk> sources, String authorizationHeader) {
        Optional<String> managedPrompt = renderManagedPrompt(question, sources, authorizationHeader);
        if (managedPrompt.isPresent()) {
            return managedPrompt.get();
        }
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是企业知识库 RAG 助手。只能基于给定资料回答；如果资料不足，明确说明不足。回答必须包含引用来源，格式如 [source:chunkIndex]。\n\n");
        prompt.append("问题：").append(question).append("\n\n资料：\n");
        for (KnowledgeChunk source : sources) {
            prompt.append("[").append(source.source()).append(":").append(source.chunkIndex()).append("] ")
                    .append(source.content()).append("\n\n");
        }
        return prompt.toString();
    }

    private Optional<String> renderManagedPrompt(String question, List<KnowledgeChunk> sources, String authorizationHeader) {
        if (promptServiceBaseUrl.isBlank()) {
            return Optional.empty();
        }
        StringBuilder sourceText = new StringBuilder();
        for (KnowledgeChunk source : sources) {
            sourceText.append("[").append(source.source()).append(":").append(source.chunkIndex()).append("] ")
                    .append(source.content()).append("\n\n");
        }
        Map<String, Object> body = Map.of(
                "scene", "rag_answer",
                "caller", "rag-service",
                "variables", Map.of("question", question, "sources", sourceText.toString())
        );
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(normalizeBaseUrl(promptServiceBaseUrl) + "/render"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            if (authorizationHeader != null && !authorizationHeader.isBlank()) {
                builder.header("Authorization", authorizationHeader.trim());
            }
            HttpRequest request = builder.build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return Optional.empty();
            }
            Map<String, Object> payload = objectMapper.readValue(response.body(), new TypeReference<>() {});
            Object data = payload.get("data");
            if (data instanceof Map<?, ?> dataMap) {
                Object renderedPrompt = dataMap.get("renderedPrompt");
                if (renderedPrompt instanceof String prompt && !prompt.isBlank()) {
                    return Optional.of(prompt);
                }
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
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
        String normalized = baseUrl == null ? "" : baseUrl.trim();
        return normalized.endsWith("/") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private String env(String name) {
        return envValue(name);
    }

    private String envOrDefault(String name, String fallback) {
        String value = env(name);
        return value.isBlank() ? fallback : value;
    }

    private static String envValue(String name) {
        return Optional.ofNullable(System.getenv(name)).orElse("").trim();
    }
}
