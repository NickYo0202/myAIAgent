package com.example.agentplatform.service.prompt;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PromptTemplateRendererTest {
    @Test
    void rendersVariablesAndLeavesPlainText() {
        PromptTemplateRenderer renderer = new PromptTemplateRenderer();

        String rendered = renderer.render("问题：{{ question }}\n资料：{{sources}}", Map.of(
                "question", "电话是多少？",
                "sources", "电话：13800000000"
        ));

        assertEquals("问题：电话是多少？\n资料：电话：13800000000", rendered);
    }

    @Test
    void missingVariableRendersEmptyString() {
        PromptTemplateRenderer renderer = new PromptTemplateRenderer();

        assertEquals("问题：", renderer.render("问题：{{question}}", Map.of()));
    }
}
