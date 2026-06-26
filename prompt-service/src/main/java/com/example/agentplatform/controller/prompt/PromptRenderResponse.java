package com.example.agentplatform.controller.prompt;

public record PromptRenderResponse(String templateId, String versionId, String scene, String renderedPrompt) {
}
