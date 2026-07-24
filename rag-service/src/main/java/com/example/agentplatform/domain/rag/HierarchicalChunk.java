package com.example.agentplatform.domain.rag;

import java.util.List;
import java.util.Map;

public record HierarchicalChunk(
        String id,
        ChunkLevel level,
        String parentChunkId,
        String documentId,
        String title,
        List<String> headingPath,
        int pageStart,
        int pageEnd,
        int blockStart,
        int blockEnd,
        String sourceAnchor,
        String content,
        String retrievalText,
        int tokenCount,
        String parserVersion,
        String chunkerVersion,
        Map<String, Object> metadata
) {
    public HierarchicalChunk {
        id = id == null ? "" : id;
        level = level == null ? ChunkLevel.CHILD : level;
        parentChunkId = parentChunkId == null ? "" : parentChunkId;
        documentId = documentId == null ? "" : documentId;
        title = title == null ? "" : title;
        headingPath = headingPath == null ? List.of() : List.copyOf(headingPath);
        pageStart = Math.max(0, pageStart);
        pageEnd = Math.max(pageStart, pageEnd);
        blockStart = Math.max(0, blockStart);
        blockEnd = Math.max(blockStart, blockEnd);
        sourceAnchor = sourceAnchor == null ? "" : sourceAnchor;
        content = content == null ? "" : content;
        retrievalText = retrievalText == null ? content : retrievalText;
        tokenCount = Math.max(1, tokenCount);
        parserVersion = parserVersion == null ? "" : parserVersion;
        chunkerVersion = chunkerVersion == null ? "" : chunkerVersion;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public boolean isParent() {
        return level == ChunkLevel.PARENT;
    }

    public boolean isChild() {
        return level == ChunkLevel.CHILD;
    }
}
