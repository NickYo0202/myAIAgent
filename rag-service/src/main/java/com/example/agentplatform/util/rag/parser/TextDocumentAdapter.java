package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.DocumentBlock;
import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.SourceSpan;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class TextDocumentAdapter implements DocumentFormatAdapter {
    private static final Pattern LIST_ITEM = Pattern.compile("^\\s*(?:[-*•]|\\d+[.)、]|[一二三四五六七八九十]+[、.])\\s+(.+)$");
    private static final Pattern NUMBERED_HEADING = Pattern.compile(
            "^\\s*(?:(\\d+(?:\\.\\d+)*)|([一二三四五六七八九十]+))[、.)]?\\s*([^。！？!?]{1,80})$");
    private static final Pattern TERMINAL = Pattern.compile("[。！？!?；;,.，]$");

    @Override
    public boolean supports(String filename, String contentType) {
        return filename.endsWith(".txt") || contentType.toLowerCase().startsWith("text/");
    }

    @Override
    public ParsedDocument parse(String documentId,
                                String filename,
                                String contentType,
                                byte[] bytes) {
        String source = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
        ParserSupport.checkCharacterBudget(source.length());
        List<DocumentBlock> blocks = new ArrayList<>();
        List<String> headingPath = ParserSupport.mutablePath();
        String title = ParserSupport.fallbackTitle(filename);
        int offset = 0;
        StringBuilder paragraph = new StringBuilder();
        int paragraphStart = 0;
        String[] lines = source.split("\\n", -1);
        for (String line : lines) {
            int lineStart = offset;
            offset += line.length() + 1;
            String trimmed = line.trim();
            if (trimmed.isBlank()) {
                flushParagraph(blocks, headingPath, paragraph, paragraphStart, Math.max(paragraphStart, lineStart), source);
                paragraph = new StringBuilder();
                paragraphStart = offset;
                continue;
            }

            HeadingCandidate heading = heading(trimmed);
            Matcher listMatcher = LIST_ITEM.matcher(line);
            if (heading != null) {
                flushParagraph(blocks, headingPath, paragraph, paragraphStart, lineStart, source);
                paragraph = new StringBuilder();
                ParserSupport.updateHeadingPath(headingPath, heading.level(), heading.text());
                if (blocks.stream().noneMatch(block -> block.type() == DocumentBlockType.HEADING)) {
                    title = heading.text();
                }
                int index = blocks.size();
                blocks.add(ParserSupport.block(index, DocumentBlockType.HEADING, heading.text(), heading.level(),
                        ParserSupport.cleanPath(headingPath),
                        span(index, lineStart, lineStart + line.length(), source, "txt"),
                        List.of(), Map.of("format", "text", "reliable", heading.reliable())));
                paragraphStart = offset;
            } else if (listMatcher.matches()) {
                flushParagraph(blocks, headingPath, paragraph, paragraphStart, lineStart, source);
                paragraph = new StringBuilder();
                int index = blocks.size();
                blocks.add(ParserSupport.block(index, DocumentBlockType.LIST_ITEM, listMatcher.group(1).trim(), 0,
                        ParserSupport.cleanPath(headingPath),
                        span(index, lineStart, lineStart + line.length(), source, "txt"),
                        List.of(), Map.of("format", "text")));
                paragraphStart = offset;
            } else {
                if (paragraph.isEmpty()) {
                    paragraphStart = lineStart;
                } else {
                    paragraph.append('\n');
                }
                paragraph.append(line);
            }
        }
        flushParagraph(blocks, headingPath, paragraph, paragraphStart, source.length(), source);
        return new ParsedDocument(documentId, filename, title, contentType, blocks,
                ParserSupport.VERSION, Map.of("format", "text"));
    }

    private void flushParagraph(List<DocumentBlock> blocks,
                                List<String> headingPath,
                                StringBuilder paragraph,
                                int start,
                                int end,
                                String source) {
        String text = paragraph.toString().trim();
        if (text.isBlank()) {
            return;
        }
        int index = blocks.size();
        blocks.add(ParserSupport.block(index, DocumentBlockType.PARAGRAPH, text, 0,
                ParserSupport.cleanPath(headingPath), span(index, start, Math.min(source.length(), end), source, "txt"),
                List.of(), Map.of("format", "text")));
    }

    private SourceSpan span(int blockIndex, int start, int end, String source, String prefix) {
        int line = 1;
        for (int i = 0; i < Math.min(start, source.length()); i++) {
            if (source.charAt(i) == '\n') {
                line++;
            }
        }
        return new SourceSpan(0, 0, blockIndex, blockIndex, start, end,
                prefix + ":L" + line + ":I" + start + "-" + end);
    }

    private HeadingCandidate heading(String value) {
        if (value.matches("^[-*•].*")) {
            return null;
        }
        Matcher numbered = NUMBERED_HEADING.matcher(value);
        if (numbered.matches()) {
            int level = numbered.group(1) == null ? 1 : numbered.group(1).split("\\.").length;
            return new HeadingCandidate(numbered.group(3).trim(), level, true);
        }
        if (value.length() <= 48 && (value.endsWith("：") || value.endsWith(":"))) {
            return new HeadingCandidate(value.substring(0, value.length() - 1).trim(), 1, true);
        }
        if (value.length() <= 24 && !TERMINAL.matcher(value).find() && value.split("\\s+").length <= 8) {
            return new HeadingCandidate(value, 1, false);
        }
        return null;
    }

    private record HeadingCandidate(String text, int level, boolean reliable) {
    }
}
