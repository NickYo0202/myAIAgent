package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.DocumentBlock;
import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.SourceSpan;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class PdfDocumentAdapter implements DocumentFormatAdapter {
    @Override
    public boolean supports(String filename, String contentType) {
        return filename.endsWith(".pdf") || contentType.equalsIgnoreCase("application/pdf");
    }

    @Override
    public ParsedDocument parse(String documentId,
                                String filename,
                                String contentType,
                                byte[] bytes) throws IOException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.getNumberOfPages() == 0) {
                throw new IllegalArgumentException("PDF 不包含页面。");
            }
            if (document.getNumberOfPages() > ParserSupport.MAX_PDF_PAGES) {
                throw new IllegalArgumentException(
                        "PDF 页数超过限制：" + ParserSupport.MAX_PDF_PAGES + " 页。");
            }
            LayoutStripper stripper = new LayoutStripper();
            stripper.setSortByPosition(true);
            stripper.getText(document);
            List<PdfLine> lines = stripper.lines();
            if (lines.stream().allMatch(line -> line.text().isBlank())) {
                throw new IllegalArgumentException("PDF 未提取到文本。当前仅支持可复制文本的 PDF，扫描件需要先做 OCR。");
            }
            return toDocument(documentId, filename, contentType, document.getNumberOfPages(), lines);
        }
    }

    private ParsedDocument toDocument(String documentId,
                                      String filename,
                                      String contentType,
                                      int pageCount,
                                      List<PdfLine> lines) {
        List<DocumentBlock> blocks = new ArrayList<>();
        List<String> headingPath = ParserSupport.mutablePath();
        String title = ParserSupport.fallbackTitle(filename);
        double medianFontSize = median(lines.stream().map(PdfLine::fontSize).filter(size -> size > 0).toList());
        Map<Integer, List<PdfLine>> byPage = new HashMap<>();
        for (PdfLine line : lines) {
            byPage.computeIfAbsent(line.page(), ignored -> new ArrayList<>()).add(line);
        }

        for (int page = 1; page <= pageCount; page++) {
            List<PdfLine> pageLines = byPage.getOrDefault(page, List.of()).stream()
                    .sorted(Comparator.comparingDouble(PdfLine::y).thenComparingDouble(PdfLine::x))
                    .toList();
            int lineIndex = 0;
            while (lineIndex < pageLines.size()) {
                PdfLine line = pageLines.get(lineIndex);
                if (line.text().isBlank()) {
                    lineIndex++;
                    continue;
                }
                if (isHeading(line, medianFontSize)) {
                    int level = line.fontSize() >= medianFontSize * 1.45 ? 1 : 2;
                    ParserSupport.updateHeadingPath(headingPath, level, line.text());
                    if (blocks.stream().noneMatch(block -> block.type() == DocumentBlockType.HEADING)) {
                        title = line.text();
                    }
                    blocks.add(pdfBlock(blocks.size(), DocumentBlockType.HEADING, line.text(), level,
                            headingPath, line, line, List.of(), Map.of(
                                    "format", "pdf",
                                    "fontSize", line.fontSize(),
                                    "bold", line.bold(),
                                    "reliable", true
                            )));
                    lineIndex++;
                    continue;
                }
                if (line.columnBreaks() > 0) {
                    List<PdfLine> tableLines = new ArrayList<>();
                    tableLines.add(line);
                    int next = lineIndex + 1;
                    while (next < pageLines.size() && pageLines.get(next).columnBreaks() > 0
                            && Math.abs(pageLines.get(next).columnBreaks() - line.columnBreaks()) <= 1) {
                        tableLines.add(pageLines.get(next++));
                    }
                    if (tableLines.size() >= 2) {
                        List<List<String>> rows = tableLines.stream().map(PdfLine::cells).toList();
                        String text = rows.stream().map(row -> String.join(" | ", row))
                                .reduce((left, right) -> left + "\n" + right).orElse("");
                        blocks.add(pdfBlock(blocks.size(), DocumentBlockType.TABLE, text, 0,
                                headingPath, tableLines.get(0), tableLines.get(tableLines.size() - 1), rows,
                                Map.of("format", "pdf", "headerRows", 1)));
                        lineIndex = next;
                        continue;
                    }
                }

                StringBuilder paragraph = new StringBuilder(line.text());
                PdfLine end = line;
                int next = lineIndex + 1;
                while (next < pageLines.size()) {
                    PdfLine candidate = pageLines.get(next);
                    double verticalGap = candidate.y() - end.y();
                    if (candidate.text().isBlank()
                            || isHeading(candidate, medianFontSize)
                            || candidate.columnBreaks() > 0
                            || verticalGap > Math.max(end.height(), candidate.height()) * 1.8) {
                        break;
                    }
                    paragraph.append('\n').append(candidate.text());
                    end = candidate;
                    next++;
                }
                blocks.add(pdfBlock(blocks.size(), DocumentBlockType.PARAGRAPH, paragraph.toString(), 0,
                        headingPath, line, end, List.of(), Map.of(
                                "format", "pdf",
                                "fontSize", line.fontSize(),
                                "bold", line.bold()
                        )));
                lineIndex = next;
            }
        }
        return new ParsedDocument(documentId, filename, title, contentType, blocks,
                ParserSupport.VERSION, Map.of("format", "pdf", "pageCount", pageCount));
    }

    private DocumentBlock pdfBlock(int index,
                                   DocumentBlockType type,
                                   String text,
                                   int headingLevel,
                                   List<String> headingPath,
                                   PdfLine start,
                                   PdfLine end,
                                   List<List<String>> rows,
                                   Map<String, Object> metadata) {
        SourceSpan span = new SourceSpan(start.page(), end.page(), index, index, 0, 0,
                "pdf:p" + start.page() + ":y" + Math.round(start.y()) + "-p" + end.page() + ":y" + Math.round(end.y()));
        return ParserSupport.block(index, type, text, headingLevel, ParserSupport.cleanPath(headingPath),
                span, rows, metadata);
    }

    private boolean isHeading(PdfLine line, double medianFontSize) {
        String text = line.text().trim();
        if (text.isBlank() || text.length() > 100 || text.endsWith("。") || text.endsWith(".")) {
            return false;
        }
        return line.fontSize() >= medianFontSize * 1.20 || (line.bold() && text.length() <= 60);
    }

    private double median(List<Double> values) {
        if (values.isEmpty()) {
            return 10;
        }
        List<Double> sorted = values.stream().sorted().toList();
        int middle = sorted.size() / 2;
        return sorted.size() % 2 == 0
                ? (sorted.get(middle - 1) + sorted.get(middle)) / 2
                : sorted.get(middle);
    }

    private static final class LayoutStripper extends PDFTextStripper {
        private final List<PdfFragment> fragments = new ArrayList<>();
        private long extractedCharacters;

        private LayoutStripper() throws IOException {
        }

        @Override
        protected void writeString(String text, List<TextPosition> positions) throws IOException {
            if (text == null || text.isBlank() || positions == null || positions.isEmpty()) {
                return;
            }
            extractedCharacters += text.length();
            if (extractedCharacters > ParserSupport.MAX_EXTRACTED_CHARACTERS) {
                throw new IOException(
                        "PDF 提取文本超过限制：" + ParserSupport.MAX_EXTRACTED_CHARACTERS + " 字符。");
            }
            TextPosition first = positions.get(0);
            double averageFont = positions.stream().mapToDouble(TextPosition::getFontSizeInPt).average().orElse(0);
            double averageHeight = positions.stream().mapToDouble(TextPosition::getHeightDir).average().orElse(0);
            boolean bold = positions.stream().map(TextPosition::getFont)
                    .filter(font -> font != null && font.getName() != null)
                    .map(font -> font.getName().toLowerCase(Locale.ROOT))
                    .anyMatch(name -> name.contains("bold") || name.contains("black") || name.contains("heavy"));
            int breaks = 0;
            double previousEnd = -1;
            List<String> cells = new ArrayList<>();
            StringBuilder currentCell = new StringBuilder();
            for (TextPosition position : positions) {
                if (previousEnd >= 0 && position.getXDirAdj() - previousEnd > Math.max(12, averageFont * 1.8)) {
                    breaks++;
                    if (!currentCell.toString().isBlank()) {
                        cells.add(currentCell.toString().trim());
                    }
                    currentCell = new StringBuilder();
                }
                currentCell.append(position.getUnicode());
                previousEnd = position.getXDirAdj() + position.getWidthDirAdj();
            }
            if (!currentCell.toString().isBlank()) {
                cells.add(currentCell.toString().trim());
            }
            fragments.add(new PdfFragment(getCurrentPageNo(), text.trim(), first.getXDirAdj(), first.getYDirAdj(),
                    averageFont, averageHeight, bold, breaks, cells));
        }

        private List<PdfLine> lines() {
            List<PdfLine> lines = new ArrayList<>();
            List<PdfFragment> sorted = fragments.stream()
                    .sorted(Comparator.comparingInt(PdfFragment::page)
                            .thenComparingDouble(PdfFragment::y)
                            .thenComparingDouble(PdfFragment::x))
                    .toList();
            for (PdfFragment fragment : sorted) {
                if (!lines.isEmpty()) {
                    PdfLine previous = lines.get(lines.size() - 1);
                    if (previous.page() == fragment.page() && Math.abs(previous.y() - fragment.y()) <= 2.0) {
                        List<String> cells = new ArrayList<>(previous.cells());
                        cells.addAll(fragment.cells());
                        lines.set(lines.size() - 1, new PdfLine(previous.page(),
                                (previous.text() + " " + fragment.text()).trim(),
                                Math.min(previous.x(), fragment.x()),
                                previous.y(),
                                Math.max(previous.fontSize(), fragment.fontSize()),
                                Math.max(previous.height(), fragment.height()),
                                previous.bold() || fragment.bold(),
                                previous.columnBreaks() + fragment.columnBreaks() + 1,
                                cells));
                        continue;
                    }
                }
                lines.add(new PdfLine(fragment.page(), fragment.text(), fragment.x(), fragment.y(),
                        fragment.fontSize(), fragment.height(), fragment.bold(), fragment.columnBreaks(), fragment.cells()));
            }
            return lines;
        }
    }

    private record PdfFragment(int page,
                               String text,
                               double x,
                               double y,
                               double fontSize,
                               double height,
                               boolean bold,
                               int columnBreaks,
                               List<String> cells) {
    }

    private record PdfLine(int page,
                           String text,
                           double x,
                           double y,
                           double fontSize,
                           double height,
                           boolean bold,
                           int columnBreaks,
                           List<String> cells) {
    }
}
