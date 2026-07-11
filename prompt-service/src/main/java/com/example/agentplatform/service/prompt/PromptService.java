package com.example.agentplatform.service.prompt;

import com.example.agentplatform.controller.prompt.PromptRenderRequest;
import com.example.agentplatform.controller.prompt.PromptRenderResponse;
import com.example.agentplatform.controller.prompt.PromptTemplateCreateRequest;
import com.example.agentplatform.controller.prompt.PromptTemplateDetail;
import com.example.agentplatform.controller.prompt.PromptVersionCreateRequest;
import com.example.agentplatform.dao.prompt.PromptMapper;
import com.example.agentplatform.domain.prompt.PromptCallLog;
import com.example.agentplatform.domain.prompt.PromptTemplate;
import com.example.agentplatform.domain.prompt.PromptTemplateVersion;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class PromptService {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String SYSTEM_USER = "system";
    private static final String PRIVATE_VISIBILITY = "PRIVATE";
    private final PromptMapper mapper;
    private final PromptTemplateRenderer renderer = new PromptTemplateRenderer();

    public PromptService(PromptMapper mapper) {
        this.mapper = mapper;
    }

    @PostConstruct
    public void init() {
        mapper.createTemplateTable();
        mapper.createVersionTable();
        mapper.createCallLogTable();
        addColumnIfMissing(mapper::addTemplateOwnerUserIdColumnIfMissing);
        addColumnIfMissing(mapper::addTemplateVisibilityColumnIfMissing);
        addColumnIfMissing(mapper::addCallLogOwnerUserIdColumnIfMissing);
        dropLegacySceneUniqueIndex();
        seedDefault("rag_answer", "RAG 问答 Prompt", "只能基于给定资料回答；资料不足时说明不知道。\n\n问题：{{question}}\n\n资料：\n{{sources}}");
        seedDefault("query_rewrite", "Query Rewrite Prompt", "把用户追问改写成独立问题，保持原意，不添加历史中不存在的实体。\n\n原问题：{{query}}\n历史：{{history}}");
        seedDefault("memory_extract", "长期记忆抽取 Prompt", "从对话中抽取值得长期保存的偏好、事实和项目约束，输出 JSON。\n\n对话：{{conversation}}");
        seedDefault("chat_stream_grounded", "流式知识库回答 Prompt", "基于知识库上下文进行流式回答；没有依据时回答不知道。\n\n问题：{{question}}\n上下文：{{context}}");
    }

    public List<PromptTemplate> templates(String ownerUserId, String scene) {
        return mapper.templates(owner(ownerUserId), scene == null ? "" : scene).stream().map(this::toTemplate).toList();
    }

    public List<PromptTemplate> adminTemplates(String ownerUserId, String scene) {
        if (ownerUserId == null || ownerUserId.isBlank()) {
            return mapper.allTemplates(scene == null ? "" : scene).stream().map(this::toTemplate).toList();
        }
        return templates(ownerUserId, scene);
    }

    public PromptTemplateDetail detail(String ownerUserId, String templateId) {
        PromptTemplate template = toTemplate(requireOwnedTemplate(ownerUserId, templateId, "Prompt 模板不存在。"));
        return new PromptTemplateDetail(template, versions(templateId));
    }

    public PromptTemplate create(String ownerUserId, PromptTemplateCreateRequest request) {
        String scene = required(request.scene(), "scene");
        String name = required(request.name(), "name");
        String content = required(request.content(), "content");
        Instant now = Instant.now();
        String templateId = UUID.randomUUID().toString();
        String versionId = UUID.randomUUID().toString();
        mapper.insertTemplate(new com.example.agentplatform.dao.prompt.PromptTemplateRow(templateId, scene, name, blank(request.description()), "ACTIVE", versionId, owner(ownerUserId), PRIVATE_VISIBILITY, Timestamp.from(now), Timestamp.from(now)));
        mapper.insertVersion(new com.example.agentplatform.dao.prompt.PromptVersionRow(versionId, templateId, 1, content, writeJson(request.variables()), "ACTIVE", Timestamp.from(now)));
        return detail(ownerUserId, templateId).template();
    }

    public PromptTemplateVersion addVersion(String ownerUserId, String templateId, PromptVersionCreateRequest request) {
        required(templateId, "templateId");
        String content = required(request.content(), "content");
        requireOwnedTemplate(ownerUserId, templateId, "Prompt 模板不存在。");
        int nextVersion = mapper.maxVersionNo(templateId) + 1;
        String versionId = UUID.randomUUID().toString();
        mapper.insertVersion(new com.example.agentplatform.dao.prompt.PromptVersionRow(versionId, templateId, nextVersion, content, writeJson(request.variables()), "INACTIVE", Timestamp.from(Instant.now())));
        return toVersion(mapper.version(versionId));
    }

    public PromptTemplate activate(String ownerUserId, String templateId, String versionId) {
        String owner = owner(ownerUserId);
        requireOwnedTemplate(owner, templateId, "Prompt 模板或版本不存在。");
        if (mapper.versionOfTemplate(templateId, versionId) == null) {
            throw new IllegalArgumentException("Prompt 模板或版本不存在。");
        }
        if (mapper.activateVersion(templateId, owner, versionId, Timestamp.from(Instant.now())) == 0) {
            throw new IllegalArgumentException("Prompt 模板或版本不存在。");
        }
        mapper.markActiveVersion(templateId, versionId);
        return detail(ownerUserId, templateId).template();
    }

    public PromptTemplate updateStatus(String ownerUserId, String templateId, String status) {
        String normalized = "DISABLED".equalsIgnoreCase(status) ? "DISABLED" : "ACTIVE";
        String owner = owner(ownerUserId);
        requireOwnedTemplate(owner, templateId, "Prompt 模板不存在。");
        if (mapper.updateTemplateStatus(templateId, owner, normalized, Timestamp.from(Instant.now())) == 0) {
            throw new IllegalArgumentException("Prompt 模板不存在。");
        }
        return detail(ownerUserId, templateId).template();
    }

    public PromptRenderResponse render(String ownerUserId, PromptRenderRequest request) {
        long start = System.currentTimeMillis();
        String scene = blank(request.scene());
        PromptTemplate template = resolveTemplate(ownerUserId, request.templateId(), scene);
        PromptTemplateVersion version = toVersion(mapper.version(template.activeVersionId()));
        boolean success = false;
        String rendered = "";
        try {
            rendered = renderer.render(version.content(), request.variables());
            success = true;
            return new PromptRenderResponse(template.templateId(), version.versionId(), template.scene(), rendered);
        } finally {
            log(ownerUserId, template.templateId(), version.versionId(), template.scene(), request.variables(), rendered, request.caller(), success, System.currentTimeMillis() - start);
        }
    }

    public PromptRenderResponse renderPreview(String ownerUserId, PromptRenderRequest request) {
        PromptTemplate template = resolveTemplate(ownerUserId, request.templateId(), blank(request.scene()));
        PromptTemplateVersion version = toVersion(mapper.version(template.activeVersionId()));
        return new PromptRenderResponse(template.templateId(), version.versionId(), template.scene(), renderer.render(version.content(), request.variables()));
    }

    private List<PromptTemplateVersion> versions(String templateId) {
        return mapper.versions(templateId).stream().map(this::toVersion).toList();
    }

    public List<PromptCallLog> callLogs(String ownerUserId, String templateId) {
        if (templateId != null && !templateId.isBlank()) {
            requireOwnedTemplate(ownerUserId, templateId, "Prompt 模板不存在。");
        }
        return mapper.callLogs(owner(ownerUserId), templateId == null ? "" : templateId).stream().map(row -> new PromptCallLog(
                string(row, "id"), string(row, "template_id"), string(row, "version_id"), string(row, "scene"), string(row, "caller"), bool(row, "success"), longValue(row, "latency_ms"), instant(row, "create_time"), string(row, "owner_user_id")
        )).toList();
    }

    public List<PromptCallLog> adminCallLogs(String ownerUserId, String templateId) {
        List<Map<String, Object>> rows = ownerUserId == null || ownerUserId.isBlank()
                ? mapper.allCallLogs(templateId == null ? "" : templateId)
                : mapper.callLogs(owner(ownerUserId), templateId == null ? "" : templateId);
        return rows.stream().map(row -> new PromptCallLog(
                string(row, "id"), string(row, "template_id"), string(row, "version_id"), string(row, "scene"), string(row, "caller"), bool(row, "success"), longValue(row, "latency_ms"), instant(row, "create_time"), string(row, "owner_user_id")
        )).toList();
    }

    private void seedDefault(String scene, String name, String content) {
        if (mapper.templateByScene(SYSTEM_USER, scene) != null) {
            return;
        }
        create(SYSTEM_USER, new PromptTemplateCreateRequest(scene, name, "系统默认模板", content, List.of()));
    }

    private void dropLegacySceneUniqueIndex() {
        try {
            mapper.dropSceneUniqueIndexIfExists();
        } catch (Exception exception) {
            String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (!message.contains("check that column/key exists") && !message.contains("can't drop") && !message.contains("doesn't exist")) {
                throw exception;
            }
        }
    }

    private PromptTemplate resolveTemplate(String ownerUserId, String templateId, String scene) {
        String owner = owner(ownerUserId);
        Map<String, Object> row = templateId != null && !templateId.isBlank() ? requireOwnedTemplate(owner, templateId, "没有可用的 Prompt 模板。") : mapper.activeTemplateBySceneForRender(owner, scene);
        if (row == null || row.isEmpty()) {
            throw new IllegalArgumentException("没有可用的 Prompt 模板。");
        }
        PromptTemplate template = toTemplate(row);
        if (!"ACTIVE".equalsIgnoreCase(template.status())) {
            throw new IllegalArgumentException("Prompt 模板未启用。");
        }
        return template;
    }

    private Map<String, Object> requireOwnedTemplate(String ownerUserId, String templateId, String notFoundMessage) {
        String owner = owner(ownerUserId);
        Map<String, Object> row = mapper.template(templateId, owner);
        if (row != null && !row.isEmpty()) {
            return row;
        }
        Map<String, Object> anyOwner = mapper.templateById(templateId);
        if (anyOwner != null && !anyOwner.isEmpty()) {
            throw new PromptAccessDeniedException("forbidden");
        }
        throw new IllegalArgumentException(notFoundMessage);
    }

    private void log(String ownerUserId, String templateId, String versionId, String scene, Map<String, Object> variables, String rendered, String caller, boolean success, long latencyMs) {
        mapper.insertCallLog(new com.example.agentplatform.dao.prompt.PromptCallLogRow(UUID.randomUUID().toString(), templateId, versionId, scene, owner(ownerUserId), writeJson(variables), rendered, blank(caller), success, latencyMs, Timestamp.from(Instant.now())));
    }

    private PromptTemplate toTemplate(Map<String, Object> row) {
        return new PromptTemplate(string(row, "id"), string(row, "scene"), string(row, "name"), string(row, "description"), string(row, "status"), string(row, "active_version_id"), instant(row, "create_time"), instant(row, "update_time"), string(row, "owner_user_id"), string(row, "visibility"));
    }

    private PromptTemplateVersion toVersion(Map<String, Object> row) {
        return new PromptTemplateVersion(string(row, "id"), string(row, "template_id"), intValue(row, "version_no"), string(row, "content"), readStringList(string(row, "variables")), string(row, "status"), instant(row, "create_time"));
    }

    private String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空。");
        }
        return value.trim();
    }

    private String blank(String value) {
        return value == null ? "" : value.trim();
    }

    private String owner(String ownerUserId) {
        if (ownerUserId == null || ownerUserId.isBlank()) {
            throw new IllegalArgumentException("userId 不能为空。");
        }
        return ownerUserId.trim();
    }

    private void addColumnIfMissing(Runnable migration) {
        try {
            migration.run();
        } catch (Exception exception) {
            String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (!message.contains("duplicate column") && !message.contains("duplicate column name")) {
                throw exception;
            }
        }
    }

    private String writeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value == null ? List.of() : value);
        } catch (Exception ignored) {
            return "[]";
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            Object value = OBJECT_MAPPER.readValue(json, new TypeReference<>() {});
            if (value instanceof List<?> list) return list.stream().map(String::valueOf).toList();
        } catch (Exception ignored) {
            return List.of();
        }
        return List.of();
    }

    private String string(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        return value == null ? "" : String.valueOf(value);
    }

    private int intValue(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        return value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
    }

    private long longValue(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    private boolean bool(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number number) return number.intValue() != 0;
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private Instant instant(Map<String, Object> row, String column) {
        Object value = columnValue(row, column);
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.util.Date date) return date.toInstant();
        return Instant.now();
    }

    private Object columnValue(Map<String, Object> row, String column) {
        if (row.containsKey(column)) return row.get(column);
        String camel = toCamelCase(column);
        if (row.containsKey(camel)) return row.get(camel);
        return row.get(column.toUpperCase(java.util.Locale.ROOT));
    }

    private String toCamelCase(String value) {
        StringBuilder result = new StringBuilder();
        boolean upperNext = false;
        for (char ch : value.toCharArray()) {
            if (ch == '_') upperNext = true;
            else if (upperNext) { result.append(Character.toUpperCase(ch)); upperNext = false; }
            else result.append(ch);
        }
        return result.toString();
    }
}
