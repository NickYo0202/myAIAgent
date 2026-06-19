package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.ChunkHit;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvaluationItem;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class RagEvaluationScorer {
    public RagEvaluationItem score(RagEvalQuestion question, List<ChunkHit> hits, String answer) {
        Set<String> expected = new HashSet<>(question.expectedChunkIds() == null ? List.of() : question.expectedChunkIds());
        int matched = 0;
        int firstRank = 0;
        int keywordRank = 0;
        for (int i = 0; i < hits.size(); i++) {
            if (expected.contains(hits.get(i).chunkId())) {
                matched++;
                if (firstRank == 0) {
                    firstRank = i + 1;
                }
            }
            ChunkHit currentHit = hits.get(i);
            if (keywordRank == 0 && question.answerKeywords() != null
                    && question.answerKeywords().stream().anyMatch(keyword -> currentHit.content().contains(keyword))) {
                keywordRank = i + 1;
            }
        }
        boolean keywordHit = expected.isEmpty() && question.answerKeywords() != null && !question.answerKeywords().isEmpty()
                && hits.stream().anyMatch(hit -> question.answerKeywords().stream().anyMatch(keyword -> hit.content().contains(keyword)));
        if (firstRank == 0 && keywordHit) {
            firstRank = keywordRank == 0 ? 1 : keywordRank;
        }
        boolean hit = matched > 0 || keywordHit;
        double contextRecall = expected.isEmpty() ? (keywordHit ? 1.0 : 0.0) : (double) matched / expected.size();
        double contextPrecision = expected.isEmpty() ? (keywordHit ? 1.0 : 0.0) : (hits.isEmpty() ? 0.0 : (double) matched / hits.size());
        String lowerAnswer = answer == null ? "" : answer.toLowerCase(Locale.ROOT);
        boolean refused = lowerAnswer.contains("不知道") || lowerAnswer.contains("无法回答") || lowerAnswer.contains("没有依据");
        double answerRelevancy = answerRelevancy(question, answer);
        double faithfulness = faithfulness(answer, hits, refused);
        boolean hallucinated = !refused && faithfulness < 0.5 && !hits.isEmpty();
        return new RagEvaluationItem(question.question(), hit, firstRank, contextRecall, hits.stream().map(ChunkHit::chunkId).toList(), contextPrecision, contextRecall, answerRelevancy, faithfulness, refused, hallucinated);
    }

    private double answerRelevancy(RagEvalQuestion question, String answer) {
        if (answer == null || answer.isBlank()) {
            return 0.0;
        }
        List<String> keywords = question.answerKeywords() == null ? List.of() : question.answerKeywords();
        if (!keywords.isEmpty()) {
            long matched = keywords.stream().filter(answer::contains).count();
            return Math.min(1.0, (double) matched / keywords.size());
        }
        String expectedAnswer = question.expectedAnswer() == null ? "" : question.expectedAnswer();
        if (!expectedAnswer.isBlank()) {
            return tokenOverlap(answer, expectedAnswer);
        }
        return answer.contains(question.question()) ? 0.5 : 0.3;
    }

    private double faithfulness(String answer, List<ChunkHit> hits, boolean refused) {
        if (refused) {
            return hits.isEmpty() ? 1.0 : 0.5;
        }
        String context = hits.stream().map(ChunkHit::content).reduce("", (left, right) -> left + "\n" + right);
        if (context.isBlank() || answer == null || answer.isBlank()) {
            return 0.0;
        }
        return tokenOverlap(answer, context);
    }

    private double tokenOverlap(String left, String right) {
        Set<String> leftTokens = tokens(left);
        Set<String> rightTokens = tokens(right);
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) {
            return 0.0;
        }
        long matched = leftTokens.stream().filter(rightTokens::contains).count();
        return Math.min(1.0, (double) matched / leftTokens.size());
    }

    private Set<String> tokens(String text) {
        Set<String> tokens = new HashSet<>();
        String normalized = text == null ? "" : text.replaceAll("[^\\p{IsHan}a-zA-Z0-9]+", " ").toLowerCase(Locale.ROOT);
        for (String part : normalized.split("\\s+")) {
            if (part.length() >= 2) {
                tokens.add(part);
            }
        }
        return tokens;
    }
}
