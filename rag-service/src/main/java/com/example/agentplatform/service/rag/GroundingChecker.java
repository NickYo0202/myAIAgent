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

public class GroundingChecker {
    public GroundingCheckResult check(GroundingCheckRequest request) {
        String answer = request.answer() == null ? "" : request.answer().trim();
        List<KnowledgeChunk> sources = request.sources() == null ? List.of() : request.sources();
        if (answer.isBlank()) {
            return new GroundingCheckResult("FAIL", List.of("回答为空"), "返回低置信拒答");
        }
        if (answer.contains("暂未查询到") || answer.contains("未在当前知识库")) {
            return new GroundingCheckResult("PASS", List.of(), "");
        }
        if (answer.startsWith("根据当前知识库资料：") && answer.contains("来源：")) {
            return new GroundingCheckResult("PASS", List.of(), "");
        }
        if (sources.isEmpty()) {
            return new GroundingCheckResult("FAIL", List.of("回答没有任何知识库来源"), "必须拒答或补充来源");
        }
        boolean hasCitation = sources.stream().anyMatch(source -> answer.contains(source.source()) || answer.contains("source") || answer.contains("来源"));
        Set<String> sourceTokens = new HashSet<>();
        sources.forEach(source -> sourceTokens.addAll(Tokenizer.tokens(source.content())));
        List<String> answerTokens = Tokenizer.tokens(answer).stream().filter(token -> token.length() > 1).toList();
        long supported = answerTokens.stream().filter(sourceTokens::contains).count();
        double supportRatio = answerTokens.isEmpty() ? 0 : (double) supported / answerTokens.size();
        if (!hasCitation) {
            return new GroundingCheckResult("FAIL", List.of("回答缺少来源引用"), "补充来源文档和切片编号");
        }
        if (supportRatio < 0.18) {
            return new GroundingCheckResult("FAIL", List.of("回答内容与知识库上下文重合度过低"), "删除无依据内容或拒答");
        }
        return new GroundingCheckResult("PASS", List.of(), "");
    }
}
