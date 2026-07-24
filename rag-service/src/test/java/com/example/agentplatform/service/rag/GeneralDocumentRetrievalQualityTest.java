package com.example.agentplatform.service.rag;

import com.example.agentplatform.controller.rag.RagEvaluationRequest;
import com.example.agentplatform.dao.rag.ChunkCatalog;
import com.example.agentplatform.dao.rag.DocumentCatalog;
import com.example.agentplatform.dao.rag.EvalCatalog;
import com.example.agentplatform.domain.rag.DocumentSummary;
import com.example.agentplatform.domain.rag.HierarchicalChunk;
import com.example.agentplatform.domain.rag.KnowledgeChunk;
import com.example.agentplatform.domain.rag.ParsedDocument;
import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.example.agentplatform.domain.rag.RagEvaluationResult;
import com.example.agentplatform.util.rag.bm25.SimpleReranker;
import com.example.agentplatform.util.rag.chunk.Chunker;
import com.example.agentplatform.util.rag.chunk.HierarchicalChunker;
import com.example.agentplatform.util.rag.embedding.LocalEmbeddingModel;
import com.example.agentplatform.util.rag.parser.StructuredDocumentParser;
import com.example.agentplatform.util.rag.redis.RagRedisCache;
import com.example.agentplatform.util.rag.vector.InMemoryVectorStore;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GeneralDocumentRetrievalQualityTest {
    private static final String OWNER = "quality-user";
    private static final String GENERATION = "quality-generation";

    @Test
    void multiFormatDatasetMeetsHitAt5AndMrrThresholds() throws Exception {
        StructuredDocumentParser parser = new StructuredDocumentParser();
        HierarchicalChunker chunker = new HierarchicalChunker();
        LocalEmbeddingModel embedding = new LocalEmbeddingModel();
        InMemoryVectorStore vectors = new InMemoryVectorStore(new SimpleReranker());
        KnowledgeBase knowledgeBase = knowledgeBase(embedding, vectors);
        List<DocumentSummary> documents = new ArrayList<>();
        List<KnowledgeChunk> chunks = new ArrayList<>();
        List<RagEvalQuestion> questions = new ArrayList<>();

        addDocument(parser.parse(
                        "quality-md", "operations.md", "text/markdown",
                        "# Operations\n\n## Quotas\n\nNebulaQuota is 73 units. AuroraWindow lasts 18 minutes."
                                .getBytes(StandardCharsets.UTF_8)),
                List.of("NebulaQuota", "AuroraWindow"), chunker, embedding, vectors,
                documents, chunks, questions);
        addDocument(parser.parse(
                        "quality-txt", "security.txt", "text/plain",
                        "Security Controls\n\nCedarLock rotates after 41 days. MapleCipher uses 27 rounds."
                                .getBytes(StandardCharsets.UTF_8)),
                List.of("CedarLock", "MapleCipher"), chunker, embedding, vectors,
                documents, chunks, questions);
        addDocument(parser.parse(
                        "quality-docx", "messaging.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        docxBytes()),
                List.of("OrchidQueue", "LotusRetry"), chunker, embedding, vectors,
                documents, chunks, questions);
        addDocument(parser.parse(
                        "quality-pdf", "workers.pdf", "application/pdf", pdfBytes()),
                List.of("QuartzWorker", "TopazLease"), chunker, embedding, vectors,
                documents, chunks, questions);

        knowledgeBase.replaceOwnerSnapshot(OWNER, documents, chunks);
        RagEvaluationResult result = knowledgeBase.evaluate(
                OWNER, new RagEvaluationRequest("default", "", 20, 20, 5, questions));

        assertEquals(1.0, result.hitRateAtK(), 0.0001);
        assertEquals(1.0, result.mrr(), 0.0001);
        assertTrue(result.hitRateAtK() >= 0.85,
                () -> "Hit@5=" + result.hitRateAtK() + ", items=" + result.items());
        assertTrue(result.mrr() >= 0.70,
                () -> "MRR=" + result.mrr() + ", items=" + result.items());
    }

    private void addDocument(ParsedDocument parsed,
                             List<String> queryTerms,
                             HierarchicalChunker chunker,
                             LocalEmbeddingModel embedding,
                             InMemoryVectorStore vectors,
                             List<DocumentSummary> documents,
                             List<KnowledgeChunk> allChunks,
                             List<RagEvalQuestion> questions) {
        List<KnowledgeChunk> documentChunks = chunker.split(parsed).stream()
                .map(chunk -> knowledgeChunk(parsed, chunk))
                .toList();
        documentChunks.stream()
                .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                .forEach(chunk -> vectors.add(chunk, embedding.embed(chunk.retrievalText())));
        for (String term : queryTerms) {
            KnowledgeChunk expected = documentChunks.stream()
                    .filter(chunk -> "CHILD".equals(chunk.chunkLevel()))
                    .filter(chunk -> chunk.content().contains(term))
                    .findFirst()
                    .orElseThrow();
            questions.add(new RagEvalQuestion(
                    "What does " + term + " specify?",
                    List.of(expected.id()),
                    List.of(term),
                    "",
                    parsed.contentType()));
        }
        long childCount = documentChunks.stream().filter(chunk -> "CHILD".equals(chunk.chunkLevel())).count();
        Instant now = Instant.parse("2026-07-24T00:00:00Z");
        documents.add(new DocumentSummary(
                parsed.id(), parsed.name(), parsed.contentType(), (int) childCount, now,
                OWNER, "PRIVATE", "READY", "quality-job", 1, true, GENERATION, now));
        allChunks.addAll(documentChunks);
    }

    private KnowledgeChunk knowledgeChunk(ParsedDocument parsed, HierarchicalChunk chunk) {
        String section = chunk.headingPath().isEmpty()
                ? "Body"
                : chunk.headingPath().get(chunk.headingPath().size() - 1);
        return new KnowledgeChunk(
                chunk.id(), parsed.id(), "default", parsed.name(), parsed.title(), section,
                chunk.pageStart(), chunk.isChild() ? 1 : 0, chunk.content(), List.of(), chunk.tokenCount(),
                chunk.metadata(), GENERATION + "-" + chunk.id(), "", 0, OWNER, "PRIVATE", GENERATION,
                chunk.level().name(), chunk.parentChunkId(), chunk.pageEnd(), chunk.sourceAnchor(),
                chunk.retrievalText(), chunk.parserVersion(), chunk.chunkerVersion(),
                chunk.blockStart(), chunk.blockEnd());
    }

    private KnowledgeBase knowledgeBase(LocalEmbeddingModel embedding, InMemoryVectorStore vectors) {
        RagRedisCache cache = mock(RagRedisCache.class);
        when(cache.getRetrieve(
                anyString(), anyString(), anyInt(), anyInt(), anyInt(), any())).thenReturn(Optional.empty());
        return new KnowledgeBase(
                new Chunker(), embedding, vectors, DocumentCatalog.inMemory(), ChunkCatalog.inMemory(),
                EvalCatalog.fromEnv(null), 320, 48, 0.65, 0.35, 0, cache);
    }

    private byte[] docxBytes() throws Exception {
        try (XWPFDocument document = new XWPFDocument();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            XWPFParagraph heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("Messaging");
            document.createParagraph().createRun()
                    .setText("OrchidQueue accepts 29 messages. LotusRetry waits 13 seconds.");
            document.write(output);
            return output.toByteArray();
        }
    }

    private byte[] pdfBytes() throws Exception {
        try (PDDocument document = new PDDocument();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 18);
                content.newLineAtOffset(72, 720);
                content.showText("Worker Operations");
                content.endText();
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                content.newLineAtOffset(72, 680);
                content.showText("QuartzWorker owns 17 slots. TopazLease expires after 23 seconds.");
                content.endText();
            }
            document.save(output);
            return output.toByteArray();
        }
    }
}
