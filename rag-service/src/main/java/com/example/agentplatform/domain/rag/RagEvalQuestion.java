package com.example.agentplatform.domain.rag;

import java.util.List;

public record RagEvalQuestion(String question, List<String> expectedChunkIds, List<String> answerKeywords, String expectedAnswer, String category) {
    public RagEvalQuestion(String question, List<String> expectedChunkIds, List<String> answerKeywords) {
        this(question, expectedChunkIds, answerKeywords, "", "");
    }
}
