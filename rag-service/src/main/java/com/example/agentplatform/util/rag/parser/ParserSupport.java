package com.example.agentplatform.util.rag.parser;

import com.example.agentplatform.domain.rag.DocumentBlock;
import com.example.agentplatform.domain.rag.DocumentBlockType;
import com.example.agentplatform.domain.rag.SourceSpan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class ParserSupport {
    static final String VERSION = "structured-parser-v2";
    static final int MAX_EXTRACTED_CHARACTERS = 20_000_000;
    static final int MAX_PDF_PAGES = 2_000;

    private ParserSupport() {
    }

    static DocumentBlock block(int index,
                               DocumentBlockType type,
                               String text,
                               int headingLevel,
                               List<String> headingPath,
                               SourceSpan span,
                               List<List<String>> tableRows,
                               Map<String, Object> metadata) {
        return new DocumentBlock(
                "block-" + index,
                type,
                text == null ? "" : text,
                headingLevel,
                headingPath,
                span,
                tableRows,
                metadata
        );
    }

    static void updateHeadingPath(List<String> path, int level, String heading) {
        int normalizedLevel = Math.max(1, level);
        while (path.size() >= normalizedLevel) {
            path.remove(path.size() - 1);
        }
        while (path.size() < normalizedLevel - 1) {
            path.add("");
        }
        path.add(heading.trim());
    }

    static List<String> cleanPath(List<String> path) {
        return path.stream().filter(value -> value != null && !value.isBlank()).toList();
    }

    static String fallbackTitle(String filename) {
        String value = filename == null || filename.isBlank() ? "document" : filename;
        int extension = value.lastIndexOf('.');
        return extension > 0 ? value.substring(0, extension) : value;
    }

    static List<String> mutablePath() {
        return new ArrayList<>();
    }

    static void checkCharacterBudget(long characterCount) {
        if (characterCount > MAX_EXTRACTED_CHARACTERS) {
            throw new IllegalArgumentException(
                    "文档解压后文本超过限制：" + MAX_EXTRACTED_CHARACTERS + " 字符。");
        }
    }
}
