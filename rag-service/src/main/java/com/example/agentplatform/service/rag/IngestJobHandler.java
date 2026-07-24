package com.example.agentplatform.service.rag;

@FunctionalInterface
public interface IngestJobHandler {
    boolean process(String jobId, String workerId);
}
