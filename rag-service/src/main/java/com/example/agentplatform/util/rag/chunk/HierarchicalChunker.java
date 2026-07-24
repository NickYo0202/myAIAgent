package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.ChunkLevel;
import com.example.agentplatform.domain.rag.DocumentBlock;
import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.HierarchicalChunk;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.SourceSpan;
import com.example.agentplatform.util.rag.bm25.Tokenizer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class HierarchicalChunker {
    public static final String VERSION = "hierarchical-chunker-v2";
    public static final int DEFAULT_PARENT_TARGET = 1000;
    public static final int DEFAULT_PARENT_MAX = 1400;
    public static final int DEFAULT_CHILD_MIN = 96;
    public static final int DEFAULT_CHILD_TARGET = 320;
    public static final int DEFAULT_CHILD_MAX = 448;
    public static final int DEFAULT_CHILD_OVERLAP = 48;

    private final int parentTarget;
    private final int parentMax;
    private final int childMin;
    private final int childTarget;
    private final int childMax;
    private final int childOverlap;
    private final SemanticBoundaryRefiner semanticRefiner;

    public HierarchicalChunker() {
        this(DEFAULT_PARENT_TARGET, DEFAULT_PARENT_MAX, DEFAULT_CHILD_MIN, DEFAULT_CHILD_TARGET,
                DEFAULT_CHILD_MAX, DEFAULT_CHILD_OVERLAP, new NoopSemanticBoundaryRefiner());
    }

    public HierarchicalChunker(int parentTarget,
                               int parentMax,
                               int childMin,
                               int childTarget,
                               int childMax,
                               int childOverlap,
                               SemanticBoundaryRefiner semanticRefiner) {
        this.parentTarget = positive(parentTarget, DEFAULT_PARENT_TARGET);
        this.parentMax = Math.max(this.parentTarget, positive(parentMax, DEFAULT_PARENT_MAX));
        this.childMin = positive(childMin, DEFAULT_CHILD_MIN);
        this.childTarget = positive(childTarget, DEFAULT_CHILD_TARGET);
        this.childMax = Math.max(this.childTarget, positive(childMax, DEFAULT_CHILD_MAX));
        this.childOverlap = Math.max(0, Math.min(childOverlap, this.childTarget / 2));
        this.semanticRefiner = semanticRefiner == null ? new NoopSemanticBoundaryRefiner() : semanticRefiner;
    }

    public List<HierarchicalChunk> split(ParsedDocument document) {
        if (document == null || document.blocks().isEmpty()) {
            return List.of();
        }
        List<Unit> units = new ArrayList<>();
        for (DocumentBlock block : document.blocks()) {
            if (block.type() != DocumentBlockType.HEADING && !block.text().isBlank()) {
                units.addAll(units(block, childBodyMax(document, block.headingPath())));
            }
        }
        if (units.isEmpty()) {
            return List.of();
        }

        Set<String> semanticBoundaries = semanticBoundaries(document, units);
        List<ParentDraft> parentDrafts = parents(units, semanticBoundaries);
        List<HierarchicalChunk> chunks = new ArrayList<>();
        for (int parentIndex = 0; parentIndex < parentDrafts.size(); parentIndex++) {
            ParentDraft draft = parentDrafts.get(parentIndex);
            String parentId = stableId(document.id(), "parent", parentIndex, draft.units());
            HierarchicalChunk parent = chunk(document, ChunkLevel.PARENT, parentId, "", draft.units(),
                    Map.of("vectorized", false, "targetTokens", parentTarget, "hardMaxTokens", parentMax));
            chunks.add(parent);
            List<List<Unit>> children = children(document, draft.units());
            for (int childIndex = 0; childIndex < children.size(); childIndex++) {
                List<Unit> childUnits = children.get(childIndex);
                String childId = stableId(document.id(), parentId, childIndex, childUnits);
                chunks.add(chunk(document, ChunkLevel.CHILD, childId, parentId, childUnits,
                        Map.of(
                                "vectorized", true,
                                "minimumTokens", childMin,
                                "targetTokens", childTarget,
                                "hardMaxTokens", childMax,
                                "overlapTokens", childOverlap
                        )));
            }
        }
        return List.copyOf(chunks);
    }

    private Set<String> semanticBoundaries(ParsedDocument document, List<Unit> units) {
        boolean oversizedParagraph = document.blocks().stream()
                .anyMatch(block -> block.type() == DocumentBlockType.PARAGRAPH && tokens(block.text()) > 896);
        if (!semanticRefiner.enabled() || (document.reliableHeadingCount() >= 2 && !oversizedParagraph)) {
            return Set.of();
        }
        try {
            List<SemanticBoundaryUnit> semanticUnits = units.stream()
                    .map(unit -> new SemanticBoundaryUnit(
                            unit.id(), unit.blockId(), unit.type(), unit.content()))
                    .toList();
            Set<String> boundaries = semanticRefiner.boundaryAfter(document, semanticUnits);
            if (boundaries == null || boundaries.isEmpty()) {
                return Set.of();
            }
            Set<String> allowed = Set.copyOf(units.stream().map(Unit::id).toList());
            return boundaries.stream().filter(allowed::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
        } catch (RuntimeException exception) {
            return Set.of();
        }
    }

    private List<ParentDraft> parents(List<Unit> units, Set<String> semanticBoundaries) {
        List<ParentDraft> result = new ArrayList<>();
        List<Unit> current = new ArrayList<>();
        int currentTokens = 0;
        List<String> currentPath = List.of();
        for (List<Unit> segment : parentSegments(units, semanticBoundaries)) {
            int segmentTokens = segment.stream().mapToInt(Unit::tokenCount).sum();
            List<String> segmentPath = segment.get(0).headingPath();
            boolean headingChanged = !current.isEmpty() && !currentPath.equals(segmentPath);
            boolean exceedsMax = !current.isEmpty() && currentTokens + segmentTokens > parentMax;
            boolean targetReached = !current.isEmpty() && currentTokens >= parentTarget;
            if (headingChanged || exceedsMax || targetReached) {
                result.add(new ParentDraft(List.copyOf(current)));
                current.clear();
                currentTokens = 0;
            }
            current.addAll(segment);
            currentTokens += segmentTokens;
            currentPath = segmentPath;
        }
        if (!current.isEmpty()) {
            result.add(new ParentDraft(List.copyOf(current)));
        }
        return result;
    }

    private List<List<Unit>> parentSegments(List<Unit> units, Set<String> semanticBoundaries) {
        List<List<Unit>> structural = new ArrayList<>();
        List<Unit> current = new ArrayList<>();
        for (int index = 0; index < units.size(); index++) {
            Unit unit = units.get(index);
            current.add(unit);
            boolean last = index == units.size() - 1;
            boolean blockBoundary = last || !unit.blockId().equals(units.get(index + 1).blockId());
            if (blockBoundary || semanticBoundaries.contains(unit.id())) {
                structural.addAll(splitParentSegment(current));
                current = new ArrayList<>();
            }
        }
        return structural;
    }

    private List<List<Unit>> splitParentSegment(List<Unit> segment) {
        List<List<Unit>> result = new ArrayList<>();
        List<Unit> current = new ArrayList<>();
        int tokens = 0;
        for (Unit unit : segment) {
            if (!current.isEmpty() && tokens + unit.tokenCount() > parentMax) {
                result.add(List.copyOf(current));
                current.clear();
                tokens = 0;
            }
            current.add(unit);
            tokens += unit.tokenCount();
        }
        if (!current.isEmpty()) {
            result.add(List.copyOf(current));
        }
        return result;
    }

    private List<List<Unit>> children(ParsedDocument document, List<Unit> parentUnits) {
        int effectiveMax = childBodyMax(document, parentUnits.get(0).headingPath());
        int effectiveTarget = Math.min(childTarget, effectiveMax);
        int effectiveOverlap = Math.min(childOverlap, Math.max(0, effectiveMax / 4));
        List<List<Unit>> result = new ArrayList<>();
        List<Unit> current = new ArrayList<>();
        int currentTokens = 0;
        for (Unit unit : parentUnits) {
            if (!current.isEmpty() && currentTokens + unit.tokenCount() > effectiveMax) {
                if (currentTokens > effectiveOverlap) {
                    result.add(List.copyOf(current));
                    current = overlapTail(current, effectiveOverlap);
                    currentTokens = current.stream().mapToInt(Unit::tokenCount).sum();
                }
                if (currentTokens + unit.tokenCount() > effectiveMax) {
                    current = new ArrayList<>();
                    currentTokens = 0;
                }
            }
            current.add(unit);
            currentTokens += unit.tokenCount();
            if (currentTokens >= effectiveTarget) {
                result.add(List.copyOf(current));
                current = overlapTail(current, effectiveOverlap);
                currentTokens = current.stream().mapToInt(Unit::tokenCount).sum();
            }
        }
        if (!current.isEmpty()) {
            if (!result.isEmpty() && tokens(content(current)) < childMin) {
                List<Unit> previous = new ArrayList<>(result.remove(result.size() - 1));
                appendUnique(previous, current);
                if (tokens(content(previous)) <= effectiveMax) {
                    result.add(List.copyOf(previous));
                } else {
                    result.add(List.copyOf(previous.subList(0, previous.size() - current.size())));
                    result.add(List.copyOf(current));
                }
            } else {
                result.add(List.copyOf(current));
            }
        }
        return result;
    }

    private void appendUnique(List<Unit> target, List<Unit> source) {
        Set<String> existing = target.stream().map(Unit::id).collect(java.util.stream.Collectors.toSet());
        source.stream().filter(unit -> !existing.contains(unit.id())).forEach(target::add);
    }

    private List<Unit> overlapTail(List<Unit> units, int overlapLimit) {
        if (overlapLimit == 0) {
            return new ArrayList<>();
        }
        List<Unit> result = new ArrayList<>();
        int count = 0;
        for (int index = units.size() - 1; index >= 0; index--) {
            Unit unit = units.get(index);
            if (!result.isEmpty() && count + unit.tokenCount() > overlapLimit) {
                break;
            }
            if (unit.tokenCount() > overlapLimit && result.isEmpty()) {
                String suffix = suffixByTokens(unit.content(), overlapLimit);
                if (!suffix.isBlank()) {
                    result.add(unit.fragment(unit.id() + "-overlap", suffix));
                }
                break;
            }
            result.add(0, unit);
            count += unit.tokenCount();
        }
        return result;
    }

    private int childBodyMax(ParsedDocument document, List<String> headingPath) {
        String prefix = retrievalPrefix(document, headingPath);
        int available = 512 - tokens(prefix);
        return Math.max(32, Math.min(childMax, available));
    }

    private List<Unit> units(DocumentBlock block, int hardMax) {
        if (block.type() == DocumentBlockType.TABLE && !block.tableRows().isEmpty()) {
            return tableUnits(block, hardMax);
        }
        if (block.type() == DocumentBlockType.CODE) {
            return lineUnits(block, hardMax);
        }
        if (block.type() == DocumentBlockType.LIST_ITEM) {
            return hardUnits(block, block.text(), hardMax);
        }
        return sentenceUnits(block, hardMax);
    }

    private List<Unit> sentenceUnits(DocumentBlock block, int hardMax) {
        BreakIterator iterator = BreakIterator.getSentenceInstance(Locale.CHINA);
        iterator.setText(block.text());
        List<String> sentences = new ArrayList<>();
        int start = iterator.first();
        for (int end = iterator.next(); end != BreakIterator.DONE; start = end, end = iterator.next()) {
            String sentence = block.text().substring(start, end);
            if (!sentence.isBlank()) {
                sentences.add(sentence);
            }
        }
        if (sentences.isEmpty()) {
            sentences.add(block.text());
        }
        List<Unit> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int sequence = 0;
        for (String sentence : sentences) {
            if (tokens(sentence) > hardMax) {
                if (!current.isEmpty()) {
                    result.add(unit(block, sequence++, current.toString()));
                    current = new StringBuilder();
                }
                for (Unit unit : hardUnits(block, sentence, hardMax)) {
                    result.add(unit.withId(block.id() + "-u" + sequence++));
                }
                continue;
            }
            if (!current.isEmpty() && tokens(current + sentence) > hardMax) {
                result.add(unit(block, sequence++, current.toString()));
                current = new StringBuilder();
            }
            current.append(sentence);
        }
        if (!current.isEmpty()) {
            result.add(unit(block, sequence, current.toString()));
        }
        return result;
    }

    private List<Unit> lineUnits(DocumentBlock block, int hardMax) {
        List<Unit> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int sequence = 0;
        for (String line : block.text().split("\\n", -1)) {
            String addition = current.isEmpty() ? line : "\n" + line;
            if (!current.isEmpty() && tokens(current + addition) > hardMax) {
                result.add(unit(block, sequence++, current.toString()));
                current = new StringBuilder();
                addition = line;
            }
            if (tokens(addition) > hardMax) {
                for (Unit value : hardUnits(block, addition, hardMax)) {
                    result.add(value.withId(block.id() + "-u" + sequence++));
                }
            } else {
                current.append(addition);
            }
        }
        if (!current.isEmpty()) {
            result.add(unit(block, sequence, current.toString()));
        }
        return result;
    }

    private List<Unit> tableUnits(DocumentBlock block, int hardMax) {
        List<List<String>> rows = block.tableRows();
        String header = String.join(" | ", rows.get(0));
        if (rows.size() == 1 && tokens(header) > hardMax) {
            return hardUnits(block, header, hardMax);
        }
        List<Unit> result = new ArrayList<>();
        StringBuilder current = new StringBuilder(header);
        int sequence = 0;
        for (int index = 1; index < rows.size(); index++) {
            String row = String.join(" | ", rows.get(index));
            String addition = "\n" + row;
            if (tokens(current + addition) > hardMax && current.length() > header.length()) {
                result.add(unit(block, sequence++, current.toString()));
                current = new StringBuilder(header);
            }
            if (tokens(header + addition) > hardMax) {
                if (current.length() > header.length()) {
                    result.add(unit(block, sequence++, current.toString()));
                    current = new StringBuilder(header);
                }
                for (Unit value : hardUnits(block, header + addition, hardMax)) {
                    result.add(value.withId(block.id() + "-u" + sequence++));
                }
            } else {
                current.append(addition);
            }
        }
        if (current.length() > header.length() || rows.size() == 1) {
            result.add(unit(block, sequence, current.toString()));
        }
        return result;
    }

    private List<Unit> hardUnits(DocumentBlock block, String text, int hardMax) {
        List<Unit> result = new ArrayList<>();
        int start = 0;
        int sequence = 0;
        while (start < text.length()) {
            int low = start + 1;
            int high = text.length();
            int best = low;
            while (low <= high) {
                int middle = (low + high) >>> 1;
                int estimate = tokens(text.substring(start, middle));
                if (estimate <= hardMax) {
                    best = middle;
                    low = middle + 1;
                } else {
                    high = middle - 1;
                }
            }
            int end = best;
            if (end < text.length()) {
                int boundary = Math.max(
                        Math.max(text.lastIndexOf('\n', end - 1), text.lastIndexOf(' ', end - 1)),
                        Math.max(text.lastIndexOf('。', end - 1), text.lastIndexOf('.', end - 1))
                );
                if (boundary > start + Math.max(8, (end - start) / 2)) {
                    end = boundary + 1;
                }
            }
            String part = text.substring(start, end);
            if (!part.isBlank()) {
                result.add(unit(block, sequence++, part));
            }
            start = end;
        }
        return result;
    }

    private Unit unit(DocumentBlock block, int sequence, String content) {
        return new Unit(block.id() + "-u" + sequence, block.id(), block.type(), content,
                tokens(content), block.headingPath(), block.sourceSpan());
    }

    private HierarchicalChunk chunk(ParsedDocument document,
                                    ChunkLevel level,
                                    String id,
                                    String parentId,
                                    List<Unit> units,
                                    Map<String, Object> metadata) {
        String body = content(units);
        List<String> headingPath = units.get(0).headingPath();
        String retrieval = retrievalPrefix(document, headingPath) + body;
        SourceSpan first = units.get(0).span();
        SourceSpan last = units.get(units.size() - 1).span();
        Map<String, Object> completeMetadata = new LinkedHashMap<>(metadata);
        completeMetadata.put("blockType", units.get(0).type().name());
        completeMetadata.put("unitCount", units.size());
        return new HierarchicalChunk(
                id,
                level,
                parentId,
                document.id(),
                document.name(),
                headingPath,
                first.pageStart(),
                last.pageEnd(),
                first.blockStart(),
                last.blockEnd(),
                first.anchor() + ".." + last.anchor(),
                body,
                retrieval,
                tokens(body),
                document.parserVersion(),
                VERSION,
                completeMetadata
        );
    }

    private String content(List<Unit> units) {
        StringBuilder result = new StringBuilder();
        Unit previous = null;
        for (Unit unit : units) {
            if (previous != null) {
                if (!previous.blockId().equals(unit.blockId())
                        || previous.type() == DocumentBlockType.CODE
                        || previous.type() == DocumentBlockType.TABLE) {
                    result.append('\n');
                }
            }
            result.append(unit.content());
            previous = unit;
        }
        return result.toString();
    }

    private String stableId(String documentId, String scope, int index, List<Unit> units) {
        String anchors = units.stream().map(unit -> unit.span().anchor() + ":" + unit.content())
                .reduce((left, right) -> left + "|" + right).orElse("");
        return documentId + "-" + scope + "-" + index + "-" + sha256(anchors).substring(0, 16);
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JDK 不支持 SHA-256。", exception);
        }
    }

    private String suffixByTokens(String text, int maximumTokens) {
        int start = text.length();
        while (start > 0) {
            int candidate = start - 1;
            if (tokens(text.substring(candidate)) > maximumTokens) {
                break;
            }
            start = candidate;
        }
        return text.substring(start);
    }

    private String retrievalPrefix(ParsedDocument document, List<String> headingPath) {
        String path = headingPath == null ? "" : String.join(" > ", headingPath);
        String raw = document.name() + "\n" + (path.isBlank() ? "" : path + "\n");
        if (tokens(raw) <= 64) {
            return raw;
        }
        String bounded = prefixByTokens(raw, 63);
        return bounded.endsWith("\n") ? bounded : bounded + "\n";
    }

    private String prefixByTokens(String text, int maximumTokens) {
        int low = 0;
        int high = text.length();
        int best = 0;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (tokens(text.substring(0, middle)) <= maximumTokens) {
                best = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return text.substring(0, best);
    }

    private static int tokens(CharSequence content) {
        String text = content == null ? "" : content.toString();
        int lexicalEstimate = Tokenizer.tokens(text).size();
        int utf8Estimate = (text.getBytes(StandardCharsets.UTF_8).length + 2) / 3;
        return Math.max(1, Math.max(lexicalEstimate, utf8Estimate));
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private record ParentDraft(List<Unit> units) {
    }

    private record Unit(String id,
                        String blockId,
                        DocumentBlockType type,
                        String content,
                        int tokenCount,
                        List<String> headingPath,
                        SourceSpan span) {
        private Unit withId(String newId) {
            return new Unit(newId, blockId, type, content, tokenCount, headingPath, span);
        }

        private Unit fragment(String newId, String newContent) {
            return new Unit(newId, blockId, type, newContent,
                    tokens(newContent), headingPath, span);
        }
    }
}
