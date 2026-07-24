package com.example.agentplatform.util.rag.chunk;

import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.DocumentSource;
import com.example.agentplatform.domain.rag.HierarchicalChunk;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.util.rag.bm25.Tokenizer;
import com.example.agentplatform.util.rag.parser.StructuredDocumentParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StructuredDocumentChunkingTest {
    private static final String MARKDOWN = """
            # 平台手册

            ## 部署

            部署前需要准备 Java 17、MySQL 和 Redis。完成环境检查后，再启动服务。

            - 检查数据库连接
            - 检查对象存储

            | 配置 | 默认值 |
            | --- | --- |
            | worker | 1 |
            | timeout | 30m |

            ```java
            public void start() {
                service.start();
            }
            ```
            """;

    @Test
    void markdownParserBuildsTypedBlocksAndHeadingPaths() throws Exception {
        StructuredDocumentParser parser = new StructuredDocumentParser();

        ParsedDocument document = parser.parse(
                "doc-1",
                "platform.md",
                "text/markdown",
                MARKDOWN.getBytes(StandardCharsets.UTF_8)
        );

        assertEquals("平台手册", document.title());
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.HEADING));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.PARAGRAPH
                && block.headingPath().equals(List.of("平台手册", "部署"))));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.LIST_ITEM));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.TABLE
                && block.tableRows().size() == 3));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.CODE));
        assertTrue(document.blocks().stream().allMatch(block -> !block.sourceSpan().anchor().isBlank()));
        assertEquals("structured-parser-v2", document.parserVersion());
    }

    @Test
    void hierarchicalChunkerCreatesBoundedChildrenLinkedToParents() throws Exception {
        String repeated = "第一句用于说明通用切片策略。第二句包含数据库与缓存配置。第三句解释向量检索和关键词检索。".repeat(120);
        String markdown = "# 架构设计\n\n## 检索\n\n" + repeated;
        ParsedDocument document = new StructuredDocumentParser().parse(
                "doc-2",
                "architecture.md",
                "text/markdown",
                markdown.getBytes(StandardCharsets.UTF_8)
        );

        List<HierarchicalChunk> chunks = new HierarchicalChunker().split(document);
        List<HierarchicalChunk> parents = chunks.stream().filter(HierarchicalChunk::isParent).toList();
        List<HierarchicalChunk> children = chunks.stream().filter(HierarchicalChunk::isChild).toList();

        assertFalse(parents.isEmpty());
        assertTrue(children.size() > 1);
        assertTrue(parents.stream().allMatch(parent -> parent.tokenCount() <= 1400));
        assertTrue(children.stream().allMatch(child -> child.tokenCount() <= 448));
        assertTrue(children.stream().allMatch(child -> Tokenizer.tokens(child.retrievalText()).size() <= 512));
        assertTrue(children.stream().allMatch(child -> parents.stream()
                .anyMatch(parent -> parent.id().equals(child.parentChunkId()))));
        assertTrue(children.stream().allMatch(child -> child.retrievalText().startsWith("architecture.md\n架构设计 > 检索\n")));
        assertTrue(children.stream().allMatch(child -> markdown.contains(child.content().trim())));
        assertTrue(children.stream().allMatch(child -> "structured-parser-v2".equals(child.parserVersion())));
        assertTrue(children.stream().allMatch(child -> "hierarchical-chunker-v2".equals(child.chunkerVersion())));
    }

    @Test
    void legacyChunkerUsesGenericStructureWithoutResumeTags() {
        String resume = """
                # 项目经历
                Nova-Market 负责商品检索和知识库问答。
                2025.10 - 2025.12
                """;
        DocumentSource source = new DocumentSource("doc-3", "resume.md", "text/markdown", resume, Instant.now());

        var chunks = new Chunker().split(source, 320, 48);

        assertFalse(chunks.isEmpty());
        assertTrue(chunks.stream().noneMatch(chunk -> chunk.tags().contains("resume")));
        assertTrue(chunks.stream().anyMatch(chunk -> chunk.content().contains("Nova-Market")));
    }

    @Test
    void textParserRecognizesNumberedHeadingsListsAndParagraphs() throws Exception {
        String text = """
                1. Installation

                Prepare Java 17 and MySQL before startup.

                - Check database
                - Check object storage
                """;

        ParsedDocument document = new StructuredDocumentParser().parse(
                "doc-txt", "guide.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8));

        assertEquals("Installation", document.title());
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.HEADING));
        assertEquals(2, document.blocks().stream().filter(block -> block.type() == DocumentBlockType.LIST_ITEM).count());
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.PARAGRAPH));
    }

    @Test
    void docxParserUsesHeadingStylesAndTableRows() throws Exception {
        byte[] bytes;
        try (XWPFDocument docx = new XWPFDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            XWPFParagraph heading = docx.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("Operations Manual");
            docx.createParagraph().createRun().setText("This paragraph describes deployment.");
            XWPFTable table = docx.createTable(2, 2);
            table.getRow(0).getCell(0).setText("Key");
            table.getRow(0).getCell(1).setText("Value");
            table.getRow(1).getCell(0).setText("worker");
            table.getRow(1).getCell(1).setText("1");
            docx.write(output);
            bytes = output.toByteArray();
        }

        ParsedDocument document = new StructuredDocumentParser().parse(
                "doc-docx",
                "operations.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                bytes
        );

        assertEquals("Operations Manual", document.title());
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.HEADING));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.TABLE
                && block.tableRows().size() == 2));
    }

    @Test
    void pdfParserUsesFontAndPageLayoutMetadata() throws Exception {
        byte[] bytes;
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 18);
                content.newLineAtOffset(72, 720);
                content.showText("Architecture Guide");
                content.endText();
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                content.newLineAtOffset(72, 680);
                content.showText("The API worker processes documents asynchronously.");
                content.endText();
            }
            pdf.save(output);
            bytes = output.toByteArray();
        }

        ParsedDocument document = new StructuredDocumentParser().parse(
                "doc-pdf", "architecture.pdf", "application/pdf", bytes);

        assertEquals("Architecture Guide", document.title());
        assertEquals(1, document.metadata().get("pageCount"));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.HEADING
                && block.sourceSpan().pageStart() == 1));
        assertTrue(document.blocks().stream().anyMatch(block -> block.type() == DocumentBlockType.PARAGRAPH));
    }

    @Test
    void semanticRefinerOnlyRunsForFlatOrOversizedDocuments() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SemanticBoundaryRefiner refiner = new SemanticBoundaryRefiner() {
            @Override
            public Set<String> boundaryAfter(ParsedDocument document, List<SemanticBoundaryUnit> units) {
                calls.incrementAndGet();
                return units.isEmpty() ? Set.of() : Set.of(units.get(0).id());
            }
        };
        HierarchicalChunker chunker = new HierarchicalChunker(1000, 1400, 96, 320, 448, 48, refiner);
        ParsedDocument structured = new StructuredDocumentParser().parse(
                "structured", "structured.md", "text/markdown",
                "# A\n\n## B\n\nshort content".getBytes(StandardCharsets.UTF_8));
        ParsedDocument flat = new StructuredDocumentParser().parse(
                "flat", "flat.txt", "text/plain",
                "A normal paragraph with no reliable headings.".getBytes(StandardCharsets.UTF_8));

        chunker.split(structured);
        assertEquals(0, calls.get());
        chunker.split(flat);
        assertEquals(1, calls.get());
    }

    @Test
    void parentTargetDoesNotSplitARegularStructureBlock() throws Exception {
        String paragraph = "A structured paragraph keeps its sentences in one parent block. ".repeat(55);
        ParsedDocument document = new StructuredDocumentParser().parse(
                "single-block", "single.md", "text/markdown",
                ("# Guide\n\n" + paragraph).getBytes(StandardCharsets.UTF_8));

        List<HierarchicalChunk> parents = new HierarchicalChunker().split(document).stream()
                .filter(HierarchicalChunk::isParent)
                .toList();

        assertEquals(1, parents.size());
        assertTrue(parents.get(0).tokenCount() >= 1000);
        assertTrue(parents.get(0).tokenCount() <= 1400);
    }

    @Test
    void longAsciiParagraphUsesConservativeTokenBound() throws Exception {
        String body = "A".repeat(20_000);
        ParsedDocument document = new StructuredDocumentParser().parse(
                "ascii", "ascii.md", "text/markdown",
                ("# ASCII\n\n" + body).getBytes(StandardCharsets.UTF_8));

        List<HierarchicalChunk> chunks = new HierarchicalChunker().split(document);
        List<HierarchicalChunk> children = chunks.stream().filter(HierarchicalChunk::isChild).toList();

        assertTrue(chunks.stream().filter(HierarchicalChunk::isParent)
                .allMatch(parent -> conservativeTokens(parent.content()) <= 1400));
        assertTrue(children.size() > 1);
        assertTrue(children.stream().allMatch(child -> conservativeTokens(child.content()) <= 448));
        assertTrue(children.stream().allMatch(child -> conservativeTokens(child.retrievalText()) <= 512));
        assertTrue(children.stream().allMatch(child -> body.contains(child.content())));
    }

    @Test
    void singleRowTableCannotBypassChildHardLimit() throws Exception {
        String header = "column-" + "X".repeat(10_000);
        String markdown = "# Table\n\n| " + header + " |\n| --- |\n";
        ParsedDocument document = new StructuredDocumentParser().parse(
                "table", "table.md", "text/markdown", markdown.getBytes(StandardCharsets.UTF_8));

        List<HierarchicalChunk> children = new HierarchicalChunker().split(document).stream()
                .filter(HierarchicalChunk::isChild)
                .toList();

        assertTrue(children.size() > 1);
        assertTrue(children.stream().allMatch(child -> conservativeTokens(child.content()) <= 448));
        assertTrue(children.stream().allMatch(child -> conservativeTokens(child.retrievalText()) <= 512));
    }

    @Test
    void parserRejectsExpandedTextBeforeBuildingDocumentTree() {
        byte[] oversized = "x".repeat(20_000_001).getBytes(StandardCharsets.UTF_8);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                new StructuredDocumentParser().parse(
                        "oversized", "oversized.txt", "text/plain", oversized));

        assertTrue(error.getMessage().contains("文本超过限制"));
    }

    @Test
    void oversizedFilenameAndHeadingPrefixCannotOverflowEmbeddingLimit() throws Exception {
        String filename = "document-" + "N".repeat(2_000) + ".md";
        String heading = "H".repeat(2_000);
        ParsedDocument document = new StructuredDocumentParser().parse(
                "long-prefix", filename, "text/markdown",
                ("# " + heading + "\n\nbody content").getBytes(StandardCharsets.UTF_8));

        List<HierarchicalChunk> children = new HierarchicalChunker().split(document).stream()
                .filter(HierarchicalChunk::isChild)
                .toList();

        assertFalse(children.isEmpty());
        assertTrue(children.stream().allMatch(child -> conservativeTokens(child.retrievalText()) <= 512));
        assertTrue(children.stream().allMatch(child -> child.content().equals("body content")));
    }

    @Test
    void docxExpandedPackageIsRejectedBeforePoiBuildsTheDocumentTree() throws Exception {
        byte[] oversized;
        try (ByteArrayOutputStream output = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            byte[] block = "x".repeat(8192).getBytes(StandardCharsets.UTF_8);
            for (int index = 0; index < 10_000; index++) {
                zip.write(block);
            }
            zip.closeEntry();
            zip.finish();
            oversized = output.toByteArray();
        }

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                new StructuredDocumentParser().parse(
                        "oversized-docx", "oversized.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        oversized));

        assertTrue(error.getMessage().contains("DOCX 解压后内容超过限制"));
    }

    private int conservativeTokens(String content) {
        int lexical = Tokenizer.tokens(content).size();
        int utf8 = (content.getBytes(StandardCharsets.UTF_8).length + 2) / 3;
        return Math.max(1, Math.max(lexical, utf8));
    }
}
