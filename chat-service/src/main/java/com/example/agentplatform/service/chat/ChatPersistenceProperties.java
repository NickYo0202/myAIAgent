package com.example.agentplatform.service.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "agent.chat.persistence")
public class ChatPersistenceProperties {
    private boolean summaryEnabled;
    private boolean archiveEnabled;
    private long summaryPendingIdleMs = 30000;

    public boolean isSummaryEnabled() {
        return summaryEnabled;
    }

    public void setSummaryEnabled(boolean summaryEnabled) {
        this.summaryEnabled = summaryEnabled;
    }

    public boolean isArchiveEnabled() {
        return archiveEnabled;
    }

    public void setArchiveEnabled(boolean archiveEnabled) {
        this.archiveEnabled = archiveEnabled;
    }

    public long getSummaryPendingIdleMs() {
        return summaryPendingIdleMs;
    }

    public void setSummaryPendingIdleMs(long summaryPendingIdleMs) {
        this.summaryPendingIdleMs = Math.max(1, summaryPendingIdleMs);
    }
}
