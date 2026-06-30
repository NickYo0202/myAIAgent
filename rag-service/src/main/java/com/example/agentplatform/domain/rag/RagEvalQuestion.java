package com.example.agentplatform.domain.rag;

import java.util.List;

public record RagEvalQuestion(String questionId, String question, List<String> expectedChunkIds, List<String> answerKeywords, String expectedAnswer, String category) {
    public RagEvalQuestion(String question, List<String> expectedChunkIds, List<String> answerKeywords, String expectedAnswer, String category) {
        this("", question, expectedChunkIds, answerKeywords, expectedAnswer, category);
    }

    public RagEvalQuestion(String question, List<String> expectedChunkIds, List<String> answerKeywords) {
        this("", question, expectedChunkIds, answerKeywords, "", "");
    }

    public RagEvalQuestion {
        questionId = questionId == null ? "" : questionId;
        question = question == null ? "" : question;
        expectedChunkIds = expectedChunkIds == null ? List.of() : List.copyOf(expectedChunkIds);
        answerKeywords = answerKeywords == null ? List.of() : List.copyOf(answerKeywords);
        expectedAnswer = expectedAnswer == null ? "" : expectedAnswer;
        category = category == null ? "" : category;
    }
}
