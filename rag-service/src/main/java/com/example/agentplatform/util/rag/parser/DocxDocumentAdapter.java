package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.DocumentBlock;
import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.SourceSpan;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class DocxDocumentAdapter implements DocumentFormatAdapter {
    private static final Pattern HEADING_LEVEL = Pattern.compile(".*?(\\d+).*");

    @Override
    public boolean supports(String filename, String contentType) {
        return filename.endsWith(".docx") || contentType.toLowerCase(Locale.ROOT).contains("wordprocessingml");
    }

    @Override
    public ParsedDocument parse(String documentId,
                                String filename,
                                String contentType,
                                byte[] bytes) throws IOException {
        validateExpandedPackage(bytes);
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            List<DocumentBlock> blocks = new ArrayList<>();
            List<String> headingPath = ParserSupport.mutablePath();
            String title = ParserSupport.fallbackTitle(filename);
            long extractedCharacters = 0;
            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    String text = paragraph.getText() == null ? "" : paragraph.getText().trim();
                    extractedCharacters += text.length();
                    ParserSupport.checkCharacterBudget(extractedCharacters);
                    if (text.isBlank()) {
                        continue;
                    }
                    int headingLevel = headingLevel(paragraph);
                    DocumentBlockType type;
                    if (headingLevel > 0) {
                        type = DocumentBlockType.HEADING;
                        ParserSupport.updateHeadingPath(headingPath, headingLevel, text);
                        if (blocks.stream().noneMatch(block -> block.type() == DocumentBlockType.HEADING)) {
                            title = text;
                        }
                    } else if (paragraph.getNumID() != null) {
                        type = DocumentBlockType.LIST_ITEM;
                    } else {
                        type = DocumentBlockType.PARAGRAPH;
                    }
                    int index = blocks.size();
                    blocks.add(ParserSupport.block(index, type, text, headingLevel,
                            ParserSupport.cleanPath(headingPath), span(index, "docx"),
                            List.of(), Map.of(
                                    "format", "docx",
                                    "style", paragraph.getStyle() == null ? "" : paragraph.getStyle(),
                                    "boldRatio", boldRatio(paragraph),
                                    "reliable", headingLevel > 0
                            )));
                } else if (element instanceof XWPFTable table) {
                    List<List<String>> rows = tableRows(table);
                    if (rows.isEmpty()) {
                        continue;
                    }
                    String text = rows.stream().map(row -> String.join(" | ", row))
                            .reduce((left, right) -> left + "\n" + right).orElse("");
                    extractedCharacters += text.length();
                    ParserSupport.checkCharacterBudget(extractedCharacters);
                    int index = blocks.size();
                    blocks.add(ParserSupport.block(index, DocumentBlockType.TABLE, text, 0,
                            ParserSupport.cleanPath(headingPath), span(index, "docx"),
                            rows, Map.of("format", "docx", "headerRows", 1)));
                }
            }
            return new ParsedDocument(documentId, filename, title, contentType, blocks,
                    ParserSupport.VERSION, Map.of("format", "docx"));
        }
    }

    private void validateExpandedPackage(byte[] bytes) throws IOException {
        long expandedCharactersBudget = ParserSupport.MAX_EXTRACTED_CHARACTERS;
        long expandedBytesBudget = expandedCharactersBudget * 4L;
        long expandedBytes = 0;
        int entryCount = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > 1_000) {
                    throw new IllegalArgumentException("DOCX 压缩包条目数超过限制：1000。");
                }
                int read;
                while ((read = zip.read(buffer)) >= 0) {
                    expandedBytes += read;
                    if (expandedBytes > expandedBytesBudget) {
                        throw new IllegalArgumentException(
                                "DOCX 解压后内容超过限制：" + expandedBytesBudget + " 字节。");
                    }
                }
            }
        }
    }

    private int headingLevel(XWPFParagraph paragraph) {
        String style = paragraph.getStyle();
        if (style != null) {
            String normalized = style.toLowerCase(Locale.ROOT);
            if (normalized.contains("heading") || normalized.contains("title") || normalized.contains("标题")) {
                Matcher matcher = HEADING_LEVEL.matcher(normalized);
                return matcher.matches() ? Math.max(1, Integer.parseInt(matcher.group(1))) : 1;
            }
        }
        if (paragraph.getCTP().getPPr() != null && paragraph.getCTP().getPPr().isSetOutlineLvl()) {
            return paragraph.getCTP().getPPr().getOutlineLvl().getVal().intValue() + 1;
        }
        return 0;
    }

    private double boldRatio(XWPFParagraph paragraph) {
        List<XWPFRun> runs = paragraph.getRuns();
        if (runs.isEmpty()) {
            return 0;
        }
        long textRuns = runs.stream().filter(run -> run.getText(0) != null && !run.getText(0).isBlank()).count();
        if (textRuns == 0) {
            return 0;
        }
        long boldRuns = runs.stream()
                .filter(run -> run.getText(0) != null && !run.getText(0).isBlank() && run.isBold())
                .count();
        return boldRuns / (double) textRuns;
    }

    private List<List<String>> tableRows(XWPFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = row.getTableCells().stream()
                    .map(XWPFTableCell::getText)
                    .map(value -> value == null ? "" : value.trim())
                    .toList();
            if (cells.stream().anyMatch(value -> !value.isBlank())) {
                rows.add(cells);
            }
        }
        return rows;
    }

    private SourceSpan span(int blockIndex, String prefix) {
        return new SourceSpan(0, 0, blockIndex, blockIndex, 0, 0, prefix + ":block-" + blockIndex);
    }
}
