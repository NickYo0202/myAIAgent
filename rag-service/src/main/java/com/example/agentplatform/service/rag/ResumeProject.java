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

public record ResumeProject(String name, java.time.YearMonth start, java.time.YearMonth end, String techStack, String source, int chunkIndex) {
    public String display() {
        String base = name + " " + period();
        return techStack == null || techStack.isBlank() ? base : base + "；" + techStack;
    }

    public String period() {
        return format(start) + " - " + format(end);
    }

    private String format(java.time.YearMonth value) {
        return value == null ? "" : String.format(Locale.ROOT, "%04d.%02d", value.getYear(), value.getMonthValue());
    }
}
