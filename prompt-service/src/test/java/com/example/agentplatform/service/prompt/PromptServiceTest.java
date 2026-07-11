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
    private static final String USER_A = "user-a";
    private static final String USER_B = "user-b";

    @Test
    void templateCrudCreatesAndUpdatesTemplates() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);

        PromptTemplate created = service.create(USER_A, new PromptTemplateCreateRequest("custom_scene", "自定义场景", "说明", "问题：{{question}}", List.of("question")));
        PromptTemplate disabled = service.updateStatus(USER_A, created.templateId(), "DISABLED");
        PromptTemplate enabled = service.updateStatus(USER_A, created.templateId(), "ACTIVE");

        assertEquals("custom_scene", created.scene());
        assertEquals("自定义场景", created.name());
        assertEquals("DISABLED", disabled.status());
        assertEquals("ACTIVE", enabled.status());
        assertEquals(1, service.templates(USER_A, "custom_scene").size());
    }

    @Test
    void activatingAndRollingBackVersionsChangesActiveVersion() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        PromptTemplate template = service.create(USER_A, new PromptTemplateCreateRequest("rag_answer", "RAG 回答", "", "问题：{{question}}", List.of("question")));
        String firstVersionId = template.activeVersionId();
        PromptTemplateVersion second = service.addVersion(USER_A, template.templateId(), new PromptVersionCreateRequest("新版问题：{{question}}", List.of("question")));

        PromptTemplate activeSecond = service.activate(USER_A, template.templateId(), second.versionId());
        PromptTemplate rolledBack = service.activate(USER_A, template.templateId(), firstVersionId);

        assertEquals(second.versionId(), activeSecond.activeVersionId());
        assertEquals(firstVersionId, rolledBack.activeVersionId());
        assertEquals("ACTIVE", mapper.version(firstVersionId).get("status"));
        assertEquals("INACTIVE", mapper.version(second.versionId()).get("status"));
    }

    @Test
    void renderReplacesVariablesAndWritesCallLog() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        service.create(USER_A, new PromptTemplateCreateRequest("rag_answer", "RAG 回答", "", "问题：{{ question }}\n资料：{{sources}}", List.of("question", "sources")));

        String rendered = service.render(USER_A, new PromptRenderRequest("rag_answer", "", Map.of(
                "question", "什么是 RAG？",
                "sources", "资料 A"
        ), "rag-service")).renderedPrompt();
        List<PromptCallLog> logs = service.callLogs(USER_A, "");

        assertTrue(rendered.contains("问题：什么是 RAG？"));
        assertTrue(rendered.contains("资料：资料 A"));
        assertEquals(1, logs.size());
        assertEquals("rag-service", logs.get(0).caller());
        assertEquals("rag_answer", logs.get(0).scene());
    }

    @Test
    void ownerScopedTemplatesAndLogsStayIsolated() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        PromptTemplate ownedByA = service.create(USER_A, new PromptTemplateCreateRequest("custom_scene", "用户 A 模板", "", "A {{question}}", List.of("question")));
        service.create(USER_B, new PromptTemplateCreateRequest("custom_scene", "用户 B 模板", "", "B {{question}}", List.of("question")));

        String rendered = service.render(USER_A, new PromptRenderRequest("custom_scene", "", Map.of("question", "问题"), "test")).renderedPrompt();

        assertEquals(1, service.templates(USER_A, "custom_scene").size());
        assertEquals(1, service.templates(USER_B, "custom_scene").size());
        assertThrows(PromptAccessDeniedException.class, () -> service.detail(USER_B, ownedByA.templateId()));
        assertThrows(PromptAccessDeniedException.class, () -> service.updateStatus(USER_B, ownedByA.templateId(), "DISABLED"));
        assertThrows(PromptAccessDeniedException.class, () -> service.callLogs(USER_B, ownedByA.templateId()));
        assertTrue(rendered.startsWith("A "));
        assertEquals(1, service.callLogs(USER_A, "").size());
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
        public void addTemplateOwnerUserIdColumnIfMissing() {
        }

        @Override
        public void addTemplateVisibilityColumnIfMissing() {
        }

        @Override
        public void addCallLogOwnerUserIdColumnIfMissing() {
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
            map.put("owner_user_id", row.ownerUserId());
            map.put("visibility", row.visibility());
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
        public int activateVersion(String templateId, String ownerUserId, String versionId, Timestamp updateTime) {
            Map<String, Object> template = templates.get(templateId);
            if (template == null || !ownerUserId.equals(template.get("owner_user_id"))) {
                return 0;
            }
            template.put("active_version_id", versionId);
            template.put("update_time", updateTime);
            return 1;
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
        public int updateTemplateStatus(String templateId, String ownerUserId, String status, Timestamp updateTime) {
            Map<String, Object> template = templates.get(templateId);
            if (template == null || !ownerUserId.equals(template.get("owner_user_id"))) {
                return 0;
            }
            template.put("status", status);
            template.put("update_time", updateTime);
            return 1;
        }

        @Override
        public List<Map<String, Object>> templates(String ownerUserId, String scene) {
            return templates.values().stream()
                    .filter(template -> ownerUserId.equals(template.get("owner_user_id")))
                    .filter(template -> scene == null || scene.isBlank() || scene.equals(template.get("scene")))
                    .toList();
        }

        @Override
        public Map<String, Object> template(String templateId, String ownerUserId) {
            Map<String, Object> template = templates.get(templateId);
            return template != null && ownerUserId.equals(template.get("owner_user_id")) ? template : null;
        }

        @Override
        public Map<String, Object> templateById(String templateId) {
            return templates.get(templateId);
        }

        @Override
        public List<Map<String, Object>> allTemplates(String scene) {
            return templates.values().stream()
                    .filter(template -> scene == null || scene.isBlank() || scene.equals(template.get("scene")))
                    .toList();
        }

        @Override
        public Map<String, Object> activeTemplateByScene(String ownerUserId, String scene) {
            return templates.values().stream()
                    .filter(template -> ownerUserId.equals(template.get("owner_user_id")))
                    .filter(template -> scene.equals(template.get("scene")) && "ACTIVE".equals(template.get("status")))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public Map<String, Object> activeTemplateBySceneForRender(String ownerUserId, String scene) {
            return templates.values().stream()
                    .filter(template -> ownerUserId.equals(template.get("owner_user_id")) || "system".equals(template.get("owner_user_id")))
                    .filter(template -> scene.equals(template.get("scene")) && "ACTIVE".equals(template.get("status")))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public Map<String, Object> templateByScene(String ownerUserId, String scene) {
            return templates.values().stream()
                    .filter(template -> ownerUserId.equals(template.get("owner_user_id")))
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
            map.put("owner_user_id", row.ownerUserId());
            map.put("caller", row.caller());
            map.put("success", row.success());
            map.put("latency_ms", row.latencyMs());
            map.put("create_time", Timestamp.from(Instant.now()));
            logs.add(map);
        }

        @Override
        public List<Map<String, Object>> callLogs(String ownerUserId, String templateId) {
            return logs.stream()
                    .filter(log -> ownerUserId.equals(log.get("owner_user_id")))
                    .filter(log -> templateId == null || templateId.isBlank() || templateId.equals(log.get("template_id")))
                    .toList();
        }

        @Override
        public List<Map<String, Object>> allCallLogs(String templateId) {
            return logs.stream()
                    .filter(log -> templateId == null || templateId.isBlank() || templateId.equals(log.get("template_id")))
                    .toList();
        }
    }
}
