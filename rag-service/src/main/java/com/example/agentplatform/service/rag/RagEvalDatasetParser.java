package com.example.agentplatform.service.rag;

import com.example.agentplatform.domain.rag.RagEvalQuestion;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class RagEvalDatasetParser {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    public List<RagEvalQuestion> parse(String filename, byte[] bytes) {
        String content = new String(bytes == null ? new byte[0] : bytes, StandardCharsets.UTF_8).trim();
        if (content.isBlank()) {
            return List.of();
        }
        if ((filename != null && filename.toLowerCase().endsWith(".json")) || content.startsWith("[")) {
            return parseJson(content);
        }
        return parseCsv(content);
    }

    private List<RagEvalQuestion> parseJson(String content) {
        try {
            JsonNode root = OBJECT_MAPPER.readTree(content);
            JsonNode rowsNode = root.isArray() ? root : root.path("questions");
            if (!rowsNode.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> rows = OBJECT_MAPPER.convertValue(rowsNode, new TypeReference<>() {});
            return rows.stream().map(this::fromRow).filter(q -> !q.question().isBlank()).toList();
        } catch (Exception exception) {
            throw new IllegalArgumentException("评测集 JSON 解析失败：" + exception.getMessage(), exception);
        }
    }

    private List<RagEvalQuestion> parseCsv(String content) {
        List<String> lines = content.lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) {
            return List.of();
        }
        List<String> headers = splitCsvLine(lines.get(0));
        List<RagEvalQuestion> questions = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            List<String> values = splitCsvLine(lines.get(i));
            java.util.HashMap<String, Object> row = new java.util.HashMap<>();
            for (int j = 0; j < headers.size() && j < values.size(); j++) {
                row.put(headers.get(j).trim(), values.get(j).trim());
            }
            RagEvalQuestion question = fromRow(row);
            if (!question.question().isBlank()) {
                questions.add(question);
            }
        }
        return questions;
    }

    private RagEvalQuestion fromRow(Map<String, Object> row) {
        return new RagEvalQuestion(
                text(row, "question"),
                list(row, "expectedChunkIds", "expected_chunk_ids"),
                list(row, "answerKeywords", "answer_keywords"),
                text(row, "expectedAnswer", "expected_answer"),
                text(row, "category")
        );
    }

    private String text(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            Object value = row.get(key);
            if (value != null) {
                return String.valueOf(value).trim();
            }
        }
        return "";
    }

    private List<String> list(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            Object value = row.get(key);
            if (value instanceof List<?> list) {
                return list.stream().map(String::valueOf).map(String::trim).filter(item -> !item.isBlank()).toList();
            }
            if (value != null && !String.valueOf(value).isBlank()) {
                return Arrays.stream(String.valueOf(value).split("[;,]"))
                        .map(String::trim)
                        .filter(item -> !item.isBlank())
                        .toList();
            }
        }
        return List.of();
    }

    private List<String> splitCsvLine(String line) {
        List<String> values = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                quoted = !quoted;
            } else if (ch == ',' && !quoted) {
                values.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        values.add(current.toString());
        return values;
    }
}
