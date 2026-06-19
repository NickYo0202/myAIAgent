package com.example.agentplatform.controller.prompt;

import java.util.List;

public record PromptVersionCreateRequest(String content, List<String> variables) {
}
