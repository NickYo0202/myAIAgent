package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.DocumentBlock;
import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.SourceSpan;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.Text;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class MarkdownDocumentAdapter implements DocumentFormatAdapter {
    private static final List<Extension> EXTENSIONS = List.of(TablesExtension.create());
    private final Parser parser = Parser.builder()
            .extensions(EXTENSIONS)
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
            .build();

    @Override
    public boolean supports(String filename, String contentType) {
        return filename.endsWith(".md")
                || filename.endsWith(".markdown")
                || contentType.toLowerCase().contains("markdown");
    }

    @Override
    public ParsedDocument parse(String documentId,
                                String filename,
                                String contentType,
                                byte[] bytes) {
        String source = new String(bytes, StandardCharsets.UTF_8);
        ParserSupport.checkCharacterBudget(source.length());
        Node root = parser.parse(source);
        List<DocumentBlock> blocks = new ArrayList<>();
        List<String> headingPath = ParserSupport.mutablePath();
        String[] title = {ParserSupport.fallbackTitle(filename)};

        for (Node node = root.getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof Heading heading) {
                String text = textOf(heading).trim();
                if (blocks.stream().noneMatch(block -> block.type() == DocumentBlockType.HEADING)
                        && heading.getLevel() == 1 && !text.isBlank()) {
                    title[0] = text;
                }
                ParserSupport.updateHeadingPath(headingPath, heading.getLevel(), text);
                blocks.add(block(blocks.size(), DocumentBlockType.HEADING, text, heading.getLevel(),
                        headingPath, node, source, List.of(), Map.of("reliable", true, "format", "markdown")));
                continue;
            }
            if (node instanceof BulletList || node instanceof OrderedList) {
                addListItems(node, blocks, headingPath, source);
                continue;
            }
            if (node instanceof TableBlock) {
                List<List<String>> rows = tableRows(node);
                String text = rows.stream().map(row -> String.join(" | ", row)).reduce((a, b) -> a + "\n" + b).orElse("");
                blocks.add(block(blocks.size(), DocumentBlockType.TABLE, text, 0, headingPath,
                        node, source, rows, Map.of("format", "markdown", "headerRows", rows.isEmpty() ? 0 : 1)));
                continue;
            }
            if (node instanceof FencedCodeBlock fenced) {
                blocks.add(block(blocks.size(), DocumentBlockType.CODE, fenced.getLiteral(), 0, headingPath,
                        node, source, List.of(), Map.of("format", "markdown", "language", safe(fenced.getInfo()))));
                continue;
            }
            if (node instanceof IndentedCodeBlock indented) {
                blocks.add(block(blocks.size(), DocumentBlockType.CODE, indented.getLiteral(), 0, headingPath,
                        node, source, List.of(), Map.of("format", "markdown")));
                continue;
            }
            if (node instanceof Paragraph) {
                addParagraph(blocks, headingPath, node, source);
                continue;
            }
            addNestedBlocks(node, blocks, headingPath, source);
        }
        return new ParsedDocument(documentId, filename, title[0], contentType, blocks,
                ParserSupport.VERSION, Map.of("format", "markdown"));
    }

    private void addNestedBlocks(Node root,
                                 List<DocumentBlock> blocks,
                                 List<String> headingPath,
                                 String source) {
        for (Node child = root.getFirstChild(); child != null; child = child.getNext()) {
            if (child instanceof Paragraph) {
                addParagraph(blocks, headingPath, child, source);
            } else if (child instanceof FencedCodeBlock fenced) {
                blocks.add(block(blocks.size(), DocumentBlockType.CODE, fenced.getLiteral(), 0, headingPath,
                        child, source, List.of(), Map.of("format", "markdown", "language", safe(fenced.getInfo()))));
            } else {
                addNestedBlocks(child, blocks, headingPath, source);
            }
        }
    }

    private void addParagraph(List<DocumentBlock> blocks,
                              List<String> headingPath,
                              Node node,
                              String source) {
        String text = textOf(node).trim();
        if (!text.isBlank()) {
            blocks.add(block(blocks.size(), DocumentBlockType.PARAGRAPH, text, 0, headingPath,
                    node, source, List.of(), Map.of("format", "markdown")));
        }
    }

    private void addListItems(Node list,
                              List<DocumentBlock> blocks,
                              List<String> headingPath,
                              String source) {
        for (Node child = list.getFirstChild(); child != null; child = child.getNext()) {
            if (!(child instanceof ListItem)) {
                continue;
            }
            String text = textOf(child).trim();
            if (!text.isBlank()) {
                blocks.add(block(blocks.size(), DocumentBlockType.LIST_ITEM, text, 0, headingPath,
                        child, source, List.of(), Map.of("format", "markdown")));
            }
        }
    }

    private List<List<String>> tableRows(Node table) {
        List<List<String>> rows = new ArrayList<>();
        collectTableRows(table, rows);
        return rows;
    }

    private void collectTableRows(Node node, List<List<String>> rows) {
        if (node instanceof TableRow) {
            List<String> cells = new ArrayList<>();
            for (Node cell = node.getFirstChild(); cell != null; cell = cell.getNext()) {
                if (cell instanceof TableCell) {
                    cells.add(textOf(cell).trim());
                }
            }
            if (!cells.isEmpty()) {
                rows.add(cells);
            }
            return;
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
            collectTableRows(child, rows);
        }
    }

    private DocumentBlock block(int index,
                                DocumentBlockType type,
                                String text,
                                int headingLevel,
                                List<String> headingPath,
                                Node node,
                                String source,
                                List<List<String>> tableRows,
                                Map<String, Object> metadata) {
        int start = node.getSourceSpans().stream().mapToInt(span -> span.getInputIndex()).min().orElse(0);
        int end = node.getSourceSpans().stream()
                .mapToInt(span -> span.getInputIndex() + span.getLength())
                .max()
                .orElse(start + text.length());
        int line = node.getSourceSpans().stream().mapToInt(span -> span.getLineIndex()).min().orElse(0);
        int column = node.getSourceSpans().stream().mapToInt(span -> span.getColumnIndex()).min().orElse(0);
        SourceSpan span = new SourceSpan(0, 0, index, index, start, Math.min(source.length(), end),
                "md:L" + (line + 1) + ":C" + (column + 1) + ":I" + start + "-" + end);
        return ParserSupport.block(index, type, text, headingLevel, ParserSupport.cleanPath(headingPath),
                span, tableRows, metadata);
    }

    private static String textOf(Node node) {
        StringBuilder text = new StringBuilder();
        node.accept(new AbstractVisitor() {
            @Override
            public void visit(Text node) {
                text.append(node.getLiteral());
            }

            @Override
            public void visit(Code node) {
                text.append(node.getLiteral());
            }

            @Override
            public void visit(SoftLineBreak node) {
                text.append('\n');
            }

            @Override
            public void visit(HardLineBreak node) {
                text.append('\n');
            }
        });
        return text.toString();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
