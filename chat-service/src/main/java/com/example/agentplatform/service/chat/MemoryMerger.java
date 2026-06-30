package com.example.agentplatform.service.chat;

import com.example.agentplatform.domain.chat.LongTermMemoryRecord;
import com.example.agentplatform.domain.chat.MemoryCandidate;

import java.util.Set;

public class MemoryMerger {
    public enum Decision {
        CREATE,
        DUPLICATE,
        MERGE_NEW_VERSION,
        CONFLICT_RESOLVED
    }

    private final MemoryScorer scorer;
    private final double duplicateScore;
    private final double conflictScore;

    public MemoryMerger(MemoryScorer scorer, double duplicateScore) {
        this.scorer = scorer;
        this.duplicateScore = duplicateScore;
        this.conflictScore = Math.max(0.65, duplicateScore - 0.18);
    }

    public Decision decide(MemoryCandidate candidate, LongTermMemoryRecord existing, double vectorScore) {
        if (sameType(candidate, existing) && vectorScore >= conflictScore && isConflict(candidate.content(), existing.content())) {
            return Decision.CONFLICT_RESOLVED;
        }
        if (vectorScore >= duplicateScore) {
            return Decision.DUPLICATE;
        }
        if (!sameType(candidate, existing) || vectorScore < Math.max(0.70, duplicateScore - 0.18)) {
            return Decision.CREATE;
        }
        if (vectorScore >= conflictScore && isConflict(candidate.content(), existing.content())) {
            return Decision.CONFLICT_RESOLVED;
        }
        if (isMoreSpecific(candidate, existing)) {
            return Decision.MERGE_NEW_VERSION;
        }
        return Decision.CREATE;
    }

    private boolean sameType(MemoryCandidate candidate, LongTermMemoryRecord existing) {
        return candidate.memoryType() != null && candidate.memoryType().equals(existing.memoryType());
    }

    private boolean isMoreSpecific(MemoryCandidate candidate, LongTermMemoryRecord existing) {
        String newer = candidate.content() == null ? "" : candidate.content().trim();
        String old = existing.content() == null ? "" : existing.content().trim();
        if (newer.length() <= old.length() + 4) {
            return false;
        }
        Set<String> newerTokens = scorer.tokens(newer);
        Set<String> oldTokens = scorer.tokens(old);
        return !newerTokens.isEmpty() && (newer.contains(old) || newerTokens.stream().anyMatch(oldTokens::contains) || sharedCharacterCount(newer, old) >= 4);
    }

    private boolean isConflict(String newer, String old) {
        String n = newer == null ? "" : newer;
        String o = old == null ? "" : old;
        if (n.equals(o)) {
            return false;
        }
        return polarity(n) != 0 && polarity(o) != 0 && polarity(n) != polarity(o) && sharesMeaningfulToken(n, o);
    }

    private int polarity(String content) {
        if (content.contains("不喜欢") || content.contains("不要") || content.contains("不使用") || content.contains("禁止") || content.contains("避免")) {
            return -1;
        }
        if (content.contains("喜欢") || content.contains("使用") || content.contains("优先") || content.contains("固定用") || content.contains("希望")) {
            return 1;
        }
        return 0;
    }

    private boolean sharesMeaningfulToken(String left, String right) {
        Set<String> leftTokens = scorer.tokens(left);
        Set<String> rightTokens = scorer.tokens(right);
        return sharedCharacterCount(left, right) >= 3 || leftTokens.stream()
                .filter(token -> token.length() >= 2)
                .anyMatch(rightTokens::contains);
    }

    private int sharedCharacterCount(String left, String right) {
        int count = 0;
        for (int i = 0; i < left.length(); i++) {
            char ch = left.charAt(i);
            if (!Character.isWhitespace(ch) && right.indexOf(ch) >= 0) {
                count++;
            }
        }
        return count;
    }
}
