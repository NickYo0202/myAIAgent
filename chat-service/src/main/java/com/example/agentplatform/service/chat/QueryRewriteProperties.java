package com.example.agentplatform.service.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.query-rewrite")
public class QueryRewriteProperties {
    private boolean enabled = true;
    private String primaryProvider = "deepseek";
    private String fallbackProvider = "qwen";
    private int maxHistoryMessages = 10;
    private int maxRewrittenLength = 160;
    private int timeoutSeconds = 8;
    private Provider deepseek = new Provider("https://api.deepseek.com", "deepseek-chat", "");
    private Provider qwen = new Provider("https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3.6-plus", "");

    public boolean enabled() { return enabled; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String primaryProvider() { return primaryProvider; }
    public String getPrimaryProvider() { return primaryProvider; }
    public void setPrimaryProvider(String primaryProvider) { this.primaryProvider = primaryProvider; }
    public String fallbackProvider() { return fallbackProvider; }
    public String getFallbackProvider() { return fallbackProvider; }
    public void setFallbackProvider(String fallbackProvider) { this.fallbackProvider = fallbackProvider; }
    public int maxHistoryMessages() { return maxHistoryMessages; }
    public int getMaxHistoryMessages() { return maxHistoryMessages; }
    public void setMaxHistoryMessages(int maxHistoryMessages) { this.maxHistoryMessages = maxHistoryMessages; }
    public int maxRewrittenLength() { return maxRewrittenLength; }
    public int getMaxRewrittenLength() { return maxRewrittenLength; }
    public void setMaxRewrittenLength(int maxRewrittenLength) { this.maxRewrittenLength = maxRewrittenLength; }
    public int timeoutSeconds() { return timeoutSeconds; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public Provider deepseek() { return deepseek; }
    public Provider getDeepseek() { return deepseek; }
    public void setDeepseek(Provider deepseek) { this.deepseek = deepseek == null ? new Provider() : deepseek; }
    public Provider qwen() { return qwen; }
    public Provider getQwen() { return qwen; }
    public void setQwen(Provider qwen) { this.qwen = qwen == null ? new Provider() : qwen; }

    public static class Provider {
        private String baseUrl = "";
        private String model = "";
        private String apiKey = "";

        public Provider() {
        }

        public Provider(String baseUrl, String model, String apiKey) {
            this.baseUrl = baseUrl;
            this.model = model;
            this.apiKey = apiKey;
        }

        public String baseUrl() { return baseUrl; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String model() { return model; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String apiKey() { return apiKey; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    }
}
