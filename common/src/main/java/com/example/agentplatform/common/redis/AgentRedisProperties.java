package com.example.agentplatform.common.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "agent.redis")
public class AgentRedisProperties {
    private boolean enabled = true;
    private String env = "dev";
    private int maxValueBytes = 262144;
    private double ttlJitterRatio = 0.10;
    private final Session session = new Session();
    private final Rag rag = new Rag();
    private final Memory memory = new Memory();
    private final Version version = new Version();
    private final Stream stream = new Stream();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEnv() {
        return env;
    }

    public void setEnv(String env) {
        this.env = env;
    }

    public int getMaxValueBytes() {
        return maxValueBytes;
    }

    public void setMaxValueBytes(int maxValueBytes) {
        this.maxValueBytes = maxValueBytes;
    }

    public double getTtlJitterRatio() {
        return ttlJitterRatio;
    }

    public void setTtlJitterRatio(double ttlJitterRatio) {
        this.ttlJitterRatio = ttlJitterRatio;
    }

    public Session getSession() {
        return session;
    }

    public Rag getRag() {
        return rag;
    }

    public Memory getMemory() {
        return memory;
    }

    public Version getVersion() {
        return version;
    }

    public Stream getStream() {
        return stream;
    }

    public static class Session {
        private long recentMessageTtlSeconds = 86400;
        private long summaryTtlSeconds = 259200;
        private long summaryNullTtlSeconds = 300;
        private long stateTtlSeconds = 3600;
        private long lockTtlSeconds = 60;

        public long getRecentMessageTtlSeconds() {
            return recentMessageTtlSeconds;
        }

        public void setRecentMessageTtlSeconds(long recentMessageTtlSeconds) {
            this.recentMessageTtlSeconds = recentMessageTtlSeconds;
        }

        public long getSummaryTtlSeconds() {
            return summaryTtlSeconds;
        }

        public void setSummaryTtlSeconds(long summaryTtlSeconds) {
            this.summaryTtlSeconds = summaryTtlSeconds;
        }

        public long getSummaryNullTtlSeconds() {
            return summaryNullTtlSeconds;
        }

        public void setSummaryNullTtlSeconds(long summaryNullTtlSeconds) {
            this.summaryNullTtlSeconds = summaryNullTtlSeconds;
        }

        public long getStateTtlSeconds() {
            return stateTtlSeconds;
        }

        public void setStateTtlSeconds(long stateTtlSeconds) {
            this.stateTtlSeconds = stateTtlSeconds;
        }

        public long getLockTtlSeconds() {
            return lockTtlSeconds;
        }

        public void setLockTtlSeconds(long lockTtlSeconds) {
            this.lockTtlSeconds = lockTtlSeconds;
        }
    }

    public static class Rag {
        private long embeddingCacheTtlSeconds = 604800;
        private long resultCacheTtlSeconds = 1800;

        public long getEmbeddingCacheTtlSeconds() {
            return embeddingCacheTtlSeconds;
        }

        public void setEmbeddingCacheTtlSeconds(long embeddingCacheTtlSeconds) {
            this.embeddingCacheTtlSeconds = embeddingCacheTtlSeconds;
        }

        public long getResultCacheTtlSeconds() {
            return resultCacheTtlSeconds;
        }

        public void setResultCacheTtlSeconds(long resultCacheTtlSeconds) {
            this.resultCacheTtlSeconds = resultCacheTtlSeconds;
        }
    }

    public static class Memory {
        private long searchCacheTtlSeconds = 1800;

        public long getSearchCacheTtlSeconds() {
            return searchCacheTtlSeconds;
        }

        public void setSearchCacheTtlSeconds(long searchCacheTtlSeconds) {
            this.searchCacheTtlSeconds = searchCacheTtlSeconds;
        }
    }

    public static class Version {
        private long keyTtlSeconds = 0;

        public long getKeyTtlSeconds() {
            return keyTtlSeconds;
        }

        public void setKeyTtlSeconds(long keyTtlSeconds) {
            this.keyTtlSeconds = keyTtlSeconds;
        }
    }

    public static class Stream {
        private long replayTtlSeconds = 1800;
        private int maxEvents = 1024;
        private long cancelTtlSeconds = 1800;

        public long getReplayTtlSeconds() {
            return replayTtlSeconds;
        }

        public void setReplayTtlSeconds(long replayTtlSeconds) {
            this.replayTtlSeconds = replayTtlSeconds;
        }

        public int getMaxEvents() {
            return maxEvents;
        }

        public void setMaxEvents(int maxEvents) {
            this.maxEvents = maxEvents;
        }

        public long getCancelTtlSeconds() {
            return cancelTtlSeconds;
        }

        public void setCancelTtlSeconds(long cancelTtlSeconds) {
            this.cancelTtlSeconds = cancelTtlSeconds;
        }
    }
}
