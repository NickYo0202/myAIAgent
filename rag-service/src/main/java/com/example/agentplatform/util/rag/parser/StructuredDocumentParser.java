package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.DocumentSource;
import com.example.agentplatform.domain.rag.ParsedDocument;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

public class StructuredDocumentParser {
    private final List<DocumentFormatAdapter> adapters;

    public StructuredDocumentParser() {
        this.adapters = List.of(
                new PdfDocumentAdapter(),
                new DocxDocumentAdapter(),
                new MarkdownDocumentAdapter(),
                new TextDocumentAdapter()
        );
    }

    public ParsedDocument parse(DocumentSource source) {
        try {
            return parse(
                    source.id(),
                    source.name(),
                    source.contentType(),
                    source.content().getBytes(StandardCharsets.UTF_8)
            );
        } catch (IOException exception) {
            throw new IllegalArgumentException("文档解析失败：" + exception.getMessage(), exception);
        }
    }

    public ParsedDocument parse(String documentId,
                                String filename,
                                String contentType,
                                byte[] bytes) throws IOException {
        String safeName = filename == null || filename.isBlank() ? "upload.txt" : filename;
        String safeContentType = contentType == null ? "application/octet-stream" : contentType;
        byte[] safeBytes = bytes == null ? new byte[0] : bytes;
        if (safeContentType.toLowerCase(Locale.ROOT).startsWith("text/plain")) {
            return adapters.stream()
                    .filter(TextDocumentAdapter.class::isInstance)
                    .findFirst()
                    .orElseThrow()
                    .parse(documentId, safeName, safeContentType, safeBytes);
        }
        return adapters.stream()
                .filter(adapter -> adapter.supports(safeName.toLowerCase(Locale.ROOT), safeContentType))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "仅支持 PDF、DOCX、TXT、Markdown 文件。当前文件：" + safeName))
                .parse(documentId, safeName, safeContentType, safeBytes);
    }
}
