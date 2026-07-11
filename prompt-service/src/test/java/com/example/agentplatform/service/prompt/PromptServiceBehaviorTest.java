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
    private static final String USER_A = "user-a";

    @Test
    void seedDoesNotInsertDuplicateWhenSceneExistsButDisabled() {
        InMemoryPromptMapper mapper = new InMemoryPromptMapper();
        PromptService service = new PromptService(mapper);
        service.init();
        String templateId = service.templates("system", "rag_answer").get(0).templateId();
        service.updateStatus("system", templateId, "DISABLED");

        service.init();

        assertEquals(1, service.templates("system", "rag_answer").size());
    }

    @Test
    void activateRejectsVersionFromAnotherTemplate() {
        PromptService service = new PromptService(new InMemoryPromptMapper());
        service.init();
        String first = service.create(USER_A, new PromptTemplateCreateRequest("custom_a", "A", "", "A {{x}}", List.of("x"))).templateId();
        String second = service.create(USER_A, new PromptTemplateCreateRequest("custom_b", "B", "", "B {{x}}", List.of("x"))).templateId();
        String secondVersion = service.addVersion(USER_A, second, new PromptVersionCreateRequest("B2 {{x}}", List.of("x"))).versionId();

        assertThrows(IllegalArgumentException.class, () -> service.activate(USER_A, first, secondVersion));
    }

    private static final class InMemoryPromptMapper implements PromptMapper {
        private final Map<String, Map<String, Object>> templates = new HashMap<>();
        private final Map<String, Map<String, Object>> versions = new HashMap<>();
        private final List<Map<String, Object>> logs = new ArrayList<>();

        public void createTemplateTable() {}
        public void createVersionTable() {}
        public void createCallLogTable() {}
        public void dropSceneUniqueIndexIfExists() {}
        public void addTemplateOwnerUserIdColumnIfMissing() {}
        public void addTemplateVisibilityColumnIfMissing() {}
        public void addCallLogOwnerUserIdColumnIfMissing() {}
        public void insertTemplate(com.example.agentplatform.dao.prompt.PromptTemplateRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id()); map.put("scene", row.scene()); map.put("name", row.name()); map.put("description", row.description());
            map.put("status", row.status()); map.put("active_version_id", row.activeVersionId()); map.put("owner_user_id", row.ownerUserId()); map.put("visibility", row.visibility()); map.put("create_time", row.createTime()); map.put("update_time", row.updateTime());
            templates.put(row.id(), map);
        }
        public void insertVersion(com.example.agentplatform.dao.prompt.PromptVersionRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id()); map.put("template_id", row.templateId()); map.put("version_no", row.versionNo()); map.put("content", row.content());
            map.put("variables", row.variablesJson()); map.put("status", row.status()); map.put("create_time", row.createTime());
            versions.put(row.id(), map);
        }
        public int activateVersion(String templateId, String ownerUserId, String versionId, Timestamp updateTime) { Map<String, Object> template = templates.get(templateId); if (template == null || !ownerUserId.equals(template.get("owner_user_id"))) return 0; template.put("active_version_id", versionId); return 1; }
        public void markActiveVersion(String templateId, String versionId) {
            versions.values().stream()
                    .filter(version -> templateId.equals(version.get("template_id")))
                    .forEach(version -> version.put("status", versionId.equals(version.get("id")) ? "ACTIVE" : "INACTIVE"));
        }
        public int updateTemplateStatus(String templateId, String ownerUserId, String status, Timestamp updateTime) { Map<String, Object> template = templates.get(templateId); if (template == null || !ownerUserId.equals(template.get("owner_user_id"))) return 0; template.put("status", status); return 1; }
        public List<Map<String, Object>> templates(String ownerUserId, String scene) { return templates.values().stream().filter(t -> ownerUserId.equals(t.get("owner_user_id"))).filter(t -> scene == null || scene.isBlank() || scene.equals(t.get("scene"))).toList(); }
        public Map<String, Object> template(String templateId, String ownerUserId) { Map<String, Object> template = templates.get(templateId); return template != null && ownerUserId.equals(template.get("owner_user_id")) ? template : null; }
        public Map<String, Object> templateById(String templateId) { return templates.get(templateId); }
        public List<Map<String, Object>> allTemplates(String scene) { return templates.values().stream().filter(t -> scene == null || scene.isBlank() || scene.equals(t.get("scene"))).toList(); }
        public Map<String, Object> activeTemplateByScene(String ownerUserId, String scene) { return templates.values().stream().filter(t -> ownerUserId.equals(t.get("owner_user_id"))).filter(t -> scene.equals(t.get("scene")) && "ACTIVE".equals(t.get("status"))).findFirst().orElse(null); }
        public Map<String, Object> activeTemplateBySceneForRender(String ownerUserId, String scene) { return templates.values().stream().filter(t -> ownerUserId.equals(t.get("owner_user_id")) || "system".equals(t.get("owner_user_id"))).filter(t -> scene.equals(t.get("scene")) && "ACTIVE".equals(t.get("status"))).findFirst().orElse(null); }
        public Map<String, Object> templateByScene(String ownerUserId, String scene) { return templates.values().stream().filter(t -> ownerUserId.equals(t.get("owner_user_id"))).filter(t -> scene.equals(t.get("scene"))).findFirst().orElse(null); }
        public List<Map<String, Object>> versions(String templateId) { return versions.values().stream().filter(v -> templateId.equals(v.get("template_id"))).toList(); }
        public Map<String, Object> version(String versionId) { return versions.get(versionId); }
        public Map<String, Object> versionOfTemplate(String templateId, String versionId) { Map<String, Object> version = versions.get(versionId); return version != null && templateId.equals(version.get("template_id")) ? version : null; }
        public int maxVersionNo(String templateId) { return versions(templateId).stream().mapToInt(v -> ((Number) v.get("version_no")).intValue()).max().orElse(0); }
        public void insertCallLog(com.example.agentplatform.dao.prompt.PromptCallLogRow row) {
            Map<String, Object> map = new HashMap<>();
            map.put("id", row.id()); map.put("template_id", row.templateId()); map.put("version_id", row.versionId()); map.put("scene", row.scene());
            map.put("owner_user_id", row.ownerUserId()); map.put("caller", row.caller()); map.put("success", row.success()); map.put("latency_ms", row.latencyMs()); map.put("create_time", Timestamp.from(Instant.now()));
            logs.add(map);
        }
        public List<Map<String, Object>> callLogs(String ownerUserId, String templateId) { return logs.stream().filter(log -> ownerUserId.equals(log.get("owner_user_id"))).toList(); }
        public List<Map<String, Object>> allCallLogs(String templateId) { return logs; }
    }
}
