package com.example.agentplatform.service.prompt;

import com.example.agentplatform.controller.prompt.PromptRenderRequest;
import com.example.agentplatform.controller.prompt.PromptTemplateCreateRequest;
import com.example.agentplatform.controller.prompt.PromptVersionCreateRequest;
import com.example.agentplatform.dao.prompt.PromptCallLogRow;
import com.example.agentplatform.dao.prompt.PromptMapper;
import com.example.agentplatform.dao.prompt.PromptTemplateRow;
import com.example.agentplatform.dao.prompt.PromptVersionRow;
import com.example.agentplatform.domain.prompt.PromptCallLog;
import com.example.agentplatform.domain.prompt.PromptTemplate;
import com.example.agentplatform.domain.prompt.PromptTemplateVersion;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PromptServiceTest {
    @Test
    void templateCrudCreatesAndUpdatesTemplates() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);

        PromptTemplate created = service.create(new PromptTemplateCreateRequest("custom_scene", "自定义场景", "说明", "问题：{{question}}", List.of("question")));
        PromptTemplate disabled = service.updateStatus(created.templateId(), "DISABLED");
        PromptTemplate enabled = service.updateStatus(created.templateId(), "ACTIVE");

        assertEquals("custom_scene", created.scene());
        assertEquals("自定义场景", created.name());
        assertEquals("DISABLED", disabled.status());
        assertEquals("ACTIVE", enabled.status());
        assertEquals(1, service.templates("custom_scene").size());
    }

    @Test
    void activatingAndRollingBackVersionsChangesActiveVersion() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        PromptTemplate template = service.create(new PromptTemplateCreateRequest("rag_answer", "RAG 回答", "", "问题：{{question}}", List.of("question")));
        String firstVersionId = template.activeVersionId();
        PromptTemplateVersion second = service.addVersion(template.templateId(), new PromptVersionCreateRequest("新版问题：{{question}}", List.of("question")));

        PromptTemplate activeSecond = service.activate(template.templateId(), second.versionId());
        PromptTemplate rolledBack = service.activate(template.templateId(), firstVersionId);

        assertEquals(second.versionId(), activeSecond.activeVersionId());
        assertEquals(firstVersionId, rolledBack.activeVersionId());
        assertEquals("ACTIVE", mapper.version(firstVersionId).get("status"));
        assertEquals("INACTIVE", mapper.version(second.versionId()).get("status"));
    }

    @Test
    void renderReplacesVariablesAndWritesCallLog() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        service.create(new PromptTemplateCreateRequest("rag_answer", "RAG 回答", "", "问题：{{ question }}\n资料：{{sources}}", List.of("question", "sources")));

        String rendered = service.render(new PromptRenderRequest("rag_answer", "", Map.of(
                "question", "什么是 RAG？",
                "sources", "资料 A"
        ), "rag-service")).renderedPrompt();
        List<PromptCallLog> logs = service.callLogs("");

        assertTrue(rendered.contains("问题：什么是 RAG？"));
        assertTrue(rendered.contains("资料：资料 A"));
        assertEquals(1, logs.size());
        assertEquals("rag-service", logs.get(0).caller());
        assertEquals("rag_answer", logs.get(0).scene());
    }

    private static final class InMemoryPromptMapper implements PromptMapper {
        private final Map<String, Map<String, Object>> templates = new LinkedHashMap<>();
        private final Map<String, Map<String, Object>> versions = new LinkedHashMap<>();
        private final List<Map<String, Object>> logs = new ArrayList<>();

        @Override
        public void createTemplateTable() {
        }

        @Override
        public void createVersionTable() {
        }

        @Override
        public void createCallLogTable() {
        }

        @Override
        public void dropSceneUniqueIndexIfExists() {
        }

        @Override
        public void insertTemplate(PromptTemplateRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id());
            map.put("scene", row.scene());
            map.put("name", row.name());
            map.put("description", row.description());
            map.put("status", row.status());
            map.put("active_version_id", row.activeVersionId());
            map.put("create_time", row.createTime());
            map.put("update_time", row.updateTime());
            templates.put(row.id(), map);
        }

        @Override
        public void insertVersion(PromptVersionRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id());
            map.put("template_id", row.templateId());
            map.put("version_no", row.versionNo());
            map.put("content", row.content());
            map.put("variables", row.variablesJson());
            map.put("status", row.status());
            map.put("create_time", row.createTime());
            versions.put(row.id(), map);
        }

        @Override
        public void activateVersion(String templateId, String versionId, Timestamp updateTime) {
            templates.get(templateId).put("active_version_id", versionId);
            templates.get(templateId).put("update_time", updateTime);
        }

        @Override
        public void markActiveVersion(String templateId, String versionId) {
            for (Map<String, Object> version : versions.values()) {
                if (templateId.equals(version.get("template_id"))) {
                    version.put("status", versionId.equals(version.get("id")) ? "ACTIVE" : "INACTIVE");
                }
            }
        }

        @Override
        public void updateTemplateStatus(String templateId, String status, Timestamp updateTime) {
            templates.get(templateId).put("status", status);
            templates.get(templateId).put("update_time", updateTime);
        }

        @Override
        public List<Map<String, Object>> templates(String scene) {
            return templates.values().stream()
                    .filter(template -> scene == null || scene.isBlank() || scene.equals(template.get("scene")))
                    .toList();
        }

        @Override
        public Map<String, Object> template(String templateId) {
            return templates.get(templateId);
        }

        @Override
        public Map<String, Object> activeTemplateByScene(String scene) {
            return templates.values().stream()
                    .filter(template -> scene.equals(template.get("scene")) && "ACTIVE".equals(template.get("status")))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public Map<String, Object> templateByScene(String scene) {
            return templates.values().stream()
                    .filter(template -> scene.equals(template.get("scene")))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public List<Map<String, Object>> versions(String templateId) {
            return versions.values().stream()
                    .filter(version -> templateId.equals(version.get("template_id")))
                    .toList();
        }

        @Override
        public Map<String, Object> version(String versionId) {
            return versions.get(versionId);
        }

        @Override
        public Map<String, Object> versionOfTemplate(String templateId, String versionId) {
            Map<String, Object> version = versions.get(versionId);
            return version != null && templateId.equals(version.get("template_id")) ? version : null;
        }

        @Override
        public int maxVersionNo(String templateId) {
            return versions(templateId).stream()
                    .mapToInt(version -> ((Number) version.get("version_no")).intValue())
                    .max()
                    .orElse(0);
        }

        @Override
        public void insertCallLog(PromptCallLogRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id());
            map.put("template_id", row.templateId());
            map.put("version_id", row.versionId());
            map.put("scene", row.scene());
            map.put("caller", row.caller());
            map.put("success", row.success());
            map.put("latency_ms", row.latencyMs());
            map.put("create_time", Timestamp.from(Instant.now()));
            logs.add(map);
        }

        @Override
        public List<Map<String, Object>> callLogs(String templateId) {
            return logs.stream()
                    .filter(log -> templateId == null || templateId.isBlank() || templateId.equals(log.get("template_id")))
                    .toList();
        }
    }
}
