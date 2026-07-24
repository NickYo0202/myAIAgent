package com.example.agentplatform.service.rag;

import java.time.Duration;
import java.util.List;

public interface IngestJobQueue extends IngestJobPublisher {
    List<IngestQueueMessage> read(String consumerName, int count, Duration block);

    List<IngestQueueMessage> claimPending(String consumerName, int count, Duration minimumIdleTime);

    void acknowledge(String recordId);
}
