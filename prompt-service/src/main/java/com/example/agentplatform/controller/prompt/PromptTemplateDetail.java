package com.example.agentplatform.controller.prompt;

import com.example.agentplatform.domain.prompt.PromptTemplate;
import com.example.agentplatform.domain.prompt.PromptTemplateVersion;
import java.util.List;

public record PromptTemplateDetail(PromptTemplate template, List<PromptTemplateVersion> versions) {
}
