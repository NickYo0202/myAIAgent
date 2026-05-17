package com.example.agentplatform.service.rag;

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

import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * RAG 答案生成器。确定性简历问题先在 fallbackAnswer 中处理；llm 模式下优先 DeepSeek，
 * 失败再降级 Qwen，最后仍回到可解释的抽取式答案。
 */

public class ContextCompressor {
    public CompressedContext compress(String query, List<ChunkHit> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return new CompressedContext("", List.of());
        }
        List<String> queryTokens = Tokenizer.tokens(query);
        List<ChunkHit> selected = chunks.stream()
                .sorted(Comparator.comparingDouble(ChunkHit::rerankScore).reversed())
                .limit(5)
                .toList();
        StringBuilder context = new StringBuilder();
        for (ChunkHit chunk : selected) {
            String content = selectRelevantSentences(chunk.content(), queryTokens);
            context.append("来源：").append(chunk.source()).append(" #").append(chunk.chunkIndex()).append("\n")
                    .append(content).append("\n\n");
        }
        return new CompressedContext(context.toString().trim(), selected);
    }

    private String selectRelevantSentences(String content, List<String> queryTokens) {
        List<String> lines = Arrays.stream(content.split("(?<=[。！？!?\\n])"))
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .toList();
        if (lines.isEmpty()) {
            return trim(content, 600);
        }
        List<String> selected = lines.stream()
                .filter(line -> {
                    Set<String> lineTokens = new HashSet<>(Tokenizer.tokens(line));
                    return queryTokens.stream().anyMatch(lineTokens::contains);
                })
                .limit(4)
                .toList();
        return selected.isEmpty() ? trim(content, 600) : trim(String.join("\n", selected), 900);
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
