package com.example.agentplatform.domain.rag;

public record SourceSpan(
        int pageStart,
        int pageEnd,
        int blockStart,
        int blockEnd,
        int charStart,
        int charEnd,
        String anchor
) {
    public SourceSpan {
        pageStart = Math.max(0, pageStart);
        pageEnd = Math.max(pageStart, pageEnd);
        blockStart = Math.max(0, blockStart);
        blockEnd = Math.max(blockStart, blockEnd);
        charStart = Math.max(0, charStart);
        charEnd = Math.max(charStart, charEnd);
        anchor = anchor == null ? "" : anchor;
    }
}
