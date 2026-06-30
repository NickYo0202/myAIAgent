package com.example.agentplatform.controller.rag;

public record RagEvalRunRequest(String datasetId, String kbId, String name, Integer vectorTopN, Integer keywordTopN, Integer finalTopK, Boolean formal) {
}
