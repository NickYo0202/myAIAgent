package com.example.agentplatform.domain.rag;

import java.util.List;
import java.util.Map;

public record ParsedDocument(
        String id,
        String name,
        String title,
        String contentType,
        List<DocumentBlock> blocks,
        String parserVersion,
        Map<String, Object> metadata
) {
    public ParsedDocument {
        id = id == null ? "" : id;
        name = name == null || name.isBlank() ? "document" : name;
        title = title == null || title.isBlank() ? name : title;
        contentType = contentType == null ? "application/octet-stream" : contentType;
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        parserVersion = parserVersion == null ? "" : parserVersion;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public long reliableHeadingCount() {
        return blocks.stream()
                .filter(block -> block.type() == DocumentBlockType.HEADING)
                .filter(block -> !Boolean.FALSE.equals(block.metadata().get("reliable")))
                .count();
    }
}
