package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.ChatMessage;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class RollingChatSummaryGenerator {
    private static final int MAX_SUMMARY_LENGTH = 2000;
    private final ChatSummaryLlmClient llmClient;

    public RollingChatSummaryGenerator(ChatSummaryLlmClient llmClient) {
        this.llmClient = llmClient;
    }

    public String generate(String previousSummary, List<ChatMessage> messages) {
        String prompt = prompt(previousSummary, messages);
        return llmClient.summarize("deepseek", prompt)
                .or(() -> llmClient.summarize("qwen", prompt))
                .filter(value -> !value.isBlank())
                .map(this::limit)
                .orElseGet(() -> deterministic(previousSummary, messages));
    }

    private String prompt(String previousSummary, List<ChatMessage> messages) {
        StringBuilder prompt = new StringBuilder("请将旧摘要和新增对话合并为准确、紧凑的中文滚动摘要，最多2000字。不要补充未出现的信息。\n");
        if (previousSummary != null && !previousSummary.isBlank()) {
            prompt.append("\n旧摘要：\n").append(previousSummary.trim()).append('\n');
        }
        prompt.append("\n新增对话：\n");
        if (messages != null) {
            messages.forEach(message -> prompt.append(message.role()).append(": ")
                    .append(message.content() == null ? "" : message.content()).append('\n'));
        }
        return prompt.toString();
    }

    private String deterministic(String previousSummary, List<ChatMessage> messages) {
        StringBuilder summary = new StringBuilder(previousSummary == null ? "" : previousSummary.trim());
        if (messages != null) {
            for (ChatMessage message : messages) {
                if (summary.length() > 0) {
                    summary.append('\n');
                }
                summary.append("user".equals(message.role()) ? "用户：" : "助手：")
                        .append(message.content() == null ? "" : message.content().trim());
            }
        }
        return limitFromEnd(summary.toString());
    }

    private String limit(String summary) {
        String trimmed = summary.trim();
        return trimmed.substring(0, Math.min(MAX_SUMMARY_LENGTH, trimmed.length()));
    }

    private String limitFromEnd(String summary) {
        String trimmed = summary.trim();
        int from = Math.max(0, trimmed.length() - MAX_SUMMARY_LENGTH);
        return trimmed.substring(from);
    }
}
