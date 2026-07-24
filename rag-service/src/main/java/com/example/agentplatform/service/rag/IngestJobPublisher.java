package com.example.agentplatform.service.rag;

public interface IngestJobPublisher {
    boolean publish(String jobId);

    default void publishNonBlocking(String jobId) {
        publish(jobId);
    }
}
