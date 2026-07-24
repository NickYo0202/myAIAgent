package com.example.agentplatform.domain.rag;

import java.util.List;
import java.util.Map;

public record DocumentBlock(
        String id,
        DocumentBlockType type,
        String text,
        int headingLevel,
        List<String> headingPath,
        SourceSpan sourceSpan,
        List<List<String>> tableRows,
        Map<String, Object> metadata
) {
    public DocumentBlock {
        id = id == null ? "" : id;
        type = type == null ? DocumentBlockType.PARAGRAPH : type;
        text = text == null ? "" : text;
        headingLevel = Math.max(0, headingLevel);
        headingPath = headingPath == null ? List.of() : List.copyOf(headingPath);
        sourceSpan = sourceSpan == null ? new SourceSpan(0, 0, 0, 0, 0, 0, "") : sourceSpan;
        tableRows = tableRows == null
                ? List.of()
                : tableRows.stream().map(List::copyOf).toList();
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
