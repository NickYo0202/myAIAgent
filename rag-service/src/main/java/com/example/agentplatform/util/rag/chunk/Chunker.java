package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.ChunkDraft;
import com.example.agentplatform.domain.rag.DocumentSource;
import com.example.agentplatform.domain.rag.HierarchicalChunk;
import com.example.agentplatform.util.rag.parser.StructuredDocumentParser;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Backward-compatible adapter for callers that still consume {@link ChunkDraft}. The actual
 * parsing and splitting strategy is format-neutral and implemented by {@link StructuredDocumentParser}
 * and {@link HierarchicalChunker}.
 */
public class Chunker {
    private final StructuredDocumentParser parser;
    private final HierarchicalChunker hierarchicalChunker;

    public Chunker() {
        this(new StructuredDocumentParser(), new HierarchicalChunker());
    }

    Chunker(StructuredDocumentParser parser, HierarchicalChunker hierarchicalChunker) {
        this.parser = parser;
        this.hierarchicalChunker = hierarchicalChunker;
    }

    public List<ChunkDraft> split(DocumentSource source, int targetTokens, int overlapTokens) {
        if (source == null || source.content() == null || source.content().isBlank()) {
            return List.of();
        }
        return hierarchicalChunker.split(parser.parse(source)).stream()
                .filter(HierarchicalChunk::isChild)
                .map(this::toDraft)
                .toList();
    }

    public List<String> split(String content, int targetTokens, int overlapTokens) {
        DocumentSource source = new DocumentSource("inline", "inline.txt", "text/plain", content, java.time.Instant.EPOCH);
        return split(source, targetTokens, overlapTokens).stream().map(ChunkDraft::content).toList();
    }

    private ChunkDraft toDraft(HierarchicalChunk chunk) {
        Map<String, Object> metadata = new LinkedHashMap<>(chunk.metadata());
        metadata.put("chunkLevel", chunk.level().name());
        metadata.put("parentChunkId", chunk.parentChunkId());
        metadata.put("headingPath", chunk.headingPath());
        metadata.put("pageStart", chunk.pageStart());
        metadata.put("pageEnd", chunk.pageEnd());
        metadata.put("blockStart", chunk.blockStart());
        metadata.put("blockEnd", chunk.blockEnd());
        metadata.put("sourceAnchor", chunk.sourceAnchor());
        metadata.put("parserVersion", chunk.parserVersion());
        metadata.put("chunkerVersion", chunk.chunkerVersion());
        metadata.put("retrievalText", chunk.retrievalText());
        String section = chunk.headingPath().isEmpty()
                ? "正文"
                : chunk.headingPath().get(chunk.headingPath().size() - 1);
        return new ChunkDraft(chunk.title(), section, chunk.pageStart(), chunk.content(),
                List.of("knowledge"), chunk.tokenCount(), metadata);
    }
}
