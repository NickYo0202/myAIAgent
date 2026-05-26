package com.example.agentplatform.service.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.memory")
public class LongTermMemoryProperties {
    private boolean enabled = true;
    private String defaultUserId = "dev-user";
    private String defaultScopeType = "USER";
    private String defaultScopeId = "default";
    private int topK = 5;
    private double minScore = 0.70;
    private double duplicateScore = 0.92;
    private int maxTokens = 1000;
    private String collectionName = "user_memory_vector";
    private Embedding embedding = new Embedding();
    private Milvus milvus = new Milvus();
    private Extractor extractor = new Extractor();
    private Async async = new Async();

    public boolean enabled() { return enabled; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String defaultUserId() { return defaultUserId; }
    public String getDefaultUserId() { return defaultUserId; }
    public void setDefaultUserId(String defaultUserId) { this.defaultUserId = defaultUserId; }
    public String defaultScopeType() { return defaultScopeType; }
    public String getDefaultScopeType() { return defaultScopeType; }
    public void setDefaultScopeType(String defaultScopeType) { this.defaultScopeType = defaultScopeType; }
    public String defaultScopeId() { return defaultScopeId; }
    public String getDefaultScopeId() { return defaultScopeId; }
    public void setDefaultScopeId(String defaultScopeId) { this.defaultScopeId = defaultScopeId; }
    public int topK() { return topK; }
    public int getTopK() { return topK; }
    public void setTopK(int topK) { this.topK = topK; }
    public double minScore() { return minScore; }
    public double getMinScore() { return minScore; }
    public void setMinScore(double minScore) { this.minScore = minScore; }
    public double duplicateScore() { return duplicateScore; }
    public double getDuplicateScore() { return duplicateScore; }
    public void setDuplicateScore(double duplicateScore) { this.duplicateScore = duplicateScore; }
    public int maxTokens() { return maxTokens; }
    public int getMaxTokens() { return maxTokens; }
    public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
    public String collectionName() { return collectionName; }
    public String getCollectionName() { return collectionName; }
    public void setCollectionName(String collectionName) { this.collectionName = collectionName; }
    public Embedding embedding() { return embedding; }
    public Embedding getEmbedding() { return embedding; }
    public void setEmbedding(Embedding embedding) { this.embedding = embedding == null ? new Embedding() : embedding; }
    public Milvus milvus() { return milvus; }
    public Milvus getMilvus() { return milvus; }
    public void setMilvus(Milvus milvus) { this.milvus = milvus == null ? new Milvus() : milvus; }
    public Extractor extractor() { return extractor; }
    public Extractor getExtractor() { return extractor; }
    public void setExtractor(Extractor extractor) { this.extractor = extractor == null ? new Extractor() : extractor; }
    public Async async() { return async; }
    public Async getAsync() { return async; }
    public void setAsync(Async async) { this.async = async == null ? new Async() : async; }

    public String embeddingProvider() { return embedding.provider(); }
    public void setEmbeddingProvider(String embeddingProvider) { embedding.setProvider(embeddingProvider); }
    public String embeddingBaseUrl() { return embedding.baseUrl(); }
    public String embeddingApiKey() { return embedding.apiKey(); }
    public String embeddingModel() { return embedding.model(); }
    public int embeddingDimensions() { return embedding.dimensions(); }
    public void setEmbeddingDimensions(int embeddingDimensions) { embedding.setDimensions(embeddingDimensions); }
    public String milvusUri() { return milvus.uri(); }
    public String milvusToken() { return milvus.token(); }

    public static class Embedding {
        private String provider = "bge";
        private String baseUrl = "http://bge-service/v1";
        private String apiKey = "";
        private String model = "bge-small-zh-v1.5";
        private int dimensions = 512;

        public String provider() { return provider; }
        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String baseUrl() { return baseUrl; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String apiKey() { return apiKey; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String model() { return model; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int dimensions() { return dimensions; }
        public int getDimensions() { return dimensions; }
        public void setDimensions(int dimensions) { this.dimensions = dimensions; }
    }

    public static class Milvus {
        private String uri = "http://milvus:19530";
        private String token = "";

        public String uri() { return uri; }
        public String getUri() { return uri; }
        public void setUri(String uri) { this.uri = uri; }
        public String token() { return token; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
    }

    public static class Extractor {
        private boolean enabled = true;
        private int connectTimeoutSeconds = 15;
        private int readTimeoutSeconds = 60;
        private String primaryProvider = "deepseek";
        private String fallbackProvider = "qwen";
        private Provider deepseek = new Provider("https://api.deepseek.com", "", "deepseek-chat");
        private Provider qwen = new Provider("https://dashscope.aliyuncs.com/compatible-mode/v1", "", "qwen3.6-plus");

        public boolean enabled() { return enabled; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int connectTimeoutSeconds() { return connectTimeoutSeconds; }
        public int getConnectTimeoutSeconds() { return connectTimeoutSeconds; }
        public void setConnectTimeoutSeconds(int connectTimeoutSeconds) { this.connectTimeoutSeconds = connectTimeoutSeconds; }
        public int readTimeoutSeconds() { return readTimeoutSeconds; }
        public int getReadTimeoutSeconds() { return readTimeoutSeconds; }
        public void setReadTimeoutSeconds(int readTimeoutSeconds) { this.readTimeoutSeconds = readTimeoutSeconds; }
        public String primaryProvider() { return primaryProvider; }
        public String getPrimaryProvider() { return primaryProvider; }
        public void setPrimaryProvider(String primaryProvider) { this.primaryProvider = primaryProvider; }
        public String fallbackProvider() { return fallbackProvider; }
        public String getFallbackProvider() { return fallbackProvider; }
        public void setFallbackProvider(String fallbackProvider) { this.fallbackProvider = fallbackProvider; }
        public Provider deepseek() { return deepseek; }
        public Provider getDeepseek() { return deepseek; }
        public void setDeepseek(Provider deepseek) { this.deepseek = deepseek == null ? new Provider() : deepseek; }
        public Provider qwen() { return qwen; }
        public Provider getQwen() { return qwen; }
        public void setQwen(Provider qwen) { this.qwen = qwen == null ? new Provider() : qwen; }
    }

    public static class Provider {
        private String baseUrl = "";
        private String apiKey = "";
        private String model = "";

        public Provider() {
        }

        public Provider(String baseUrl, String apiKey, String model) {
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
        }

        public String baseUrl() { return baseUrl; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String apiKey() { return apiKey; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String model() { return model; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
    }

    public static class Async {
        private int coreSize = 1;
        private int maxSize = 4;
        private int queueCapacity = 100;
        private int keepAliveSeconds = 60;
        private String threadNamePrefix = "memory-extract-";

        public int coreSize() { return coreSize; }
        public int getCoreSize() { return coreSize; }
        public void setCoreSize(int coreSize) { this.coreSize = coreSize; }
        public int maxSize() { return maxSize; }
        public int getMaxSize() { return maxSize; }
        public void setMaxSize(int maxSize) { this.maxSize = maxSize; }
        public int queueCapacity() { return queueCapacity; }
        public int getQueueCapacity() { return queueCapacity; }
        public void setQueueCapacity(int queueCapacity) { this.queueCapacity = queueCapacity; }
        public int keepAliveSeconds() { return keepAliveSeconds; }
        public int getKeepAliveSeconds() { return keepAliveSeconds; }
        public void setKeepAliveSeconds(int keepAliveSeconds) { this.keepAliveSeconds = keepAliveSeconds; }
        public String threadNamePrefix() { return threadNamePrefix; }
        public String getThreadNamePrefix() { return threadNamePrefix; }
        public void setThreadNamePrefix(String threadNamePrefix) { this.threadNamePrefix = threadNamePrefix; }
    }
}
