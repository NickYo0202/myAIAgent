package com.example.agentplatform.controller.prompt;

import java.util.List;

public record PromptTemplateCreateRequest(String scene, String name, String description, String content, List<String> variables) {
}
