package com.example.agentplatform.controller.prompt;

import java.util.Map;

public record PromptRenderRequest(String scene, String templateId, Map<String, Object> variables, String caller) {
}
