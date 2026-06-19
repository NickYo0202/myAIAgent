package com.example.agentplatform.service.prompt;

import com.example.agentplatform.controller.prompt.PromptTemplateCreateRequest;
import com.example.agentplatform.controller.prompt.PromptVersionCreateRequest;
import com.example.agentplatform.dao.prompt.PromptMapper;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PromptServiceBehaviorTest {
    @Test
    void seedDoesNotInsertDuplicateWhenSceneExistsButDisabled() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        service.init();
        String templateId = service.templates("rag_answer").get(0).templateId();
        service.updateStatus(templateId, "DISABLED");

        service.init();

        assertEquals(1, service.templates("rag_answer").size());
    }

    @Test
    void activateRejectsVersionFromAnotherTemplate() {
        PromptService service = new PromptService(new InMemoryPromptMapper());
        service.init();
        String first = service.create(new PromptTemplateCreateRequest("custom_a", "A", "", "A {{x}}", List.of("x"))).templateId();
        String second = service.create(new PromptTemplateCreateRequest("custom_b", "B", "", "B {{x}}", List.of("x"))).templateId();
        String secondVersion = service.addVersion(second, new PromptVersionCreateRequest("B2 {{x}}", List.of("x"))).versionId();

        assertThrows(IllegalArgumentException.class, () -> service.activate(first, secondVersion));
    }

    private static final class InMemoryPromptMapper implements PromptMapper {
        private final Map<String, Map<String, Object>> templates = new HashMap<>();
        private final Map<String, Map<String, Object>> versions = new HashMap<>();
        private final List<Map<String, Object>> logs = new ArrayList<>();

        public void createTemplateTable() {}
        public void createVersionTable() {}
        public void createCallLogTable() {}
        public void dropSceneUniqueIndexIfExists() {}
        public void insertTemplate(com.example.agentplatform.dao.prompt.PromptTemplateRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id()); map.put("scene", row.scene()); map.put("name", row.name()); map.put("description", row.description());
            map.put("status", row.status()); map.put("active_version_id", row.activeVersionId()); map.put("create_time", row.createTime()); map.put("update_time", row.updateTime());
            templates.put(row.id(), map);
        }
        public void insertVersion(com.example.agentplatform.dao.prompt.PromptVersionRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id()); map.put("template_id", row.templateId()); map.put("version_no", row.versionNo()); map.put("content", row.content());
            map.put("variables", row.variablesJson()); map.put("status", row.status()); map.put("create_time", row.createTime());
            versions.put(row.id(), map);
        }
        public void activateVersion(String templateId, String versionId, Timestamp updateTime) { templates.get(templateId).put("active_version_id", versionId); }
        public void markActiveVersion(String templateId, String versionId) {
            versions.values().stream()
                    .filter(version -> templateId.equals(version.get("template_id")))
                    .forEach(version -> version.put("status", versionId.equals(version.get("id")) ? "ACTIVE" : "INACTIVE"));
        }
        public void updateTemplateStatus(String templateId, String status, Timestamp updateTime) { templates.get(templateId).put("status", status); }
        public List<Map<String, Object>> templates(String scene) { return templates.values().stream().filter(t -> scene == null || scene.isBlank() || scene.equals(t.get("scene"))).toList(); }
        public Map<String, Object> template(String templateId) { return templates.get(templateId); }
        public Map<String, Object> activeTemplateByScene(String scene) { return templates.values().stream().filter(t -> scene.equals(t.get("scene")) && "ACTIVE".equals(t.get("status"))).findFirst().orElse(null); }
        public Map<String, Object> templateByScene(String scene) { return templates.values().stream().filter(t -> scene.equals(t.get("scene"))).findFirst().orElse(null); }
        public List<Map<String, Object>> versions(String templateId) { return versions.values().stream().filter(v -> templateId.equals(v.get("template_id"))).toList(); }
        public Map<String, Object> version(String versionId) { return versions.get(versionId); }
        public Map<String, Object> versionOfTemplate(String templateId, String versionId) { Map<String, Object> version = versions.get(versionId); return version != null && templateId.equals(version.get("template_id")) ? version : null; }
        public int maxVersionNo(String templateId) { return versions(templateId).stream().mapToInt(v -> ((Number) v.get("version_no")).intValue()).max().orElse(0); }
        public void insertCallLog(com.example.agentplatform.dao.prompt.PromptCallLogRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id()); map.put("template_id", row.templateId()); map.put("version_id", row.versionId()); map.put("scene", row.scene());
            map.put("caller", row.caller()); map.put("success", row.success()); map.put("latency_ms", row.latencyMs()); map.put("create_time", Timestamp.from(Instant.now()));
            logs.add(map);
        }
        public List<Map<String, Object>> callLogs(String templateId) { return logs; }
    }
}
