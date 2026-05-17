package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.controller.rag.*;
import com.example.agentplatform.service.rag.*;
import com.example.agentplatform.domain.rag.*;
import com.example.agentplatform.dao.rag.*;
import com.example.agentplatform.util.rag.bm25.*;
import com.example.agentplatform.util.rag.chunk.*;
import com.example.agentplatform.util.rag.embedding.*;
import com.example.agentplatform.util.rag.parser.*;
import com.example.agentplatform.util.rag.redis.*;
import com.example.agentplatform.util.rag.vector.*;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import java.nio.charset.StandardCharsets;

import java.time.Instant;
import java.util.*;

public class DocumentParser {
    public DocumentSource parse(MultipartFile file) throws IOException {
        String filename = Optional.ofNullable(file.getOriginalFilename()).filter(name -> !name.isBlank()).orElse("upload.txt");
        String contentType = Optional.ofNullable(file.getContentType()).orElse("application/octet-stream");
        byte[] bytes = file.getBytes();
        String text = extractText(filename, contentType, bytes);
        return new DocumentSource(UUID.randomUUID().toString(), filename, contentType, text, Instant.now());
    }

    private String extractText(String filename, String contentType, byte[] bytes) throws IOException {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf") || contentType.equalsIgnoreCase("application/pdf")) {
            return extractPdf(bytes);
        }
        if (lower.endsWith(".docx") || contentType.contains("wordprocessingml")) {
            return extractDocx(bytes);
        }
        if (lower.endsWith(".txt") || lower.endsWith(".md") || contentType.startsWith("text/")) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        throw new IllegalArgumentException("仅支持 PDF、DOCX、TXT、Markdown 文件。当前文件：" + filename);
    }

    private String extractPdf(byte[] bytes) throws IOException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            String text = new PDFTextStripper().getText(document);
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("PDF 未提取到文本。当前仅支持可复制文本的 PDF，扫描件需要先做 OCR。");
            }
            return text;
        }
    }

    private String extractDocx(byte[] bytes) throws IOException {
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            return document.getParagraphs().stream()
                    .map(XWPFParagraph::getText)
                    .filter(text -> text != null && !text.isBlank())
                    .reduce((left, right) -> left + "\n" + right)
                    .orElse("");
        }
    }
}
