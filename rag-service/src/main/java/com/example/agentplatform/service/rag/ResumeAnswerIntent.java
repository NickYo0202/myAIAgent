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

public enum ResumeAnswerIntent {
    LATEST_PROJECT,
    LIST_PROJECTS,
    COUNT_PROJECTS,
    COUNT_WORK_EXPERIENCE,
    CONTACT_INFO,
    SKILL_SUMMARY,
    GENERIC_KB_ANSWER;

    static ResumeAnswerIntent detect(String question) {
        String text = question == null ? "" : question.trim();
        if (containsAny(text, "电话", "手机", "联系方式", "联系", "邮箱")) {
            return CONTACT_INFO;
        }
        if (containsAny(text, "最新", "最近") && containsAny(text, "项目")) {
            return LATEST_PROJECT;
        }
        if (containsAny(text, "几个项目", "多少个项目", "项目数量")) {
            return COUNT_PROJECTS;
        }
        if (containsAny(text, "几段工作经历", "几段经历", "多少段工作", "几家公司", "工作经历数量")) {
            return COUNT_WORK_EXPERIENCE;
        }
        if (containsAny(text, "有哪些项目", "项目有哪些", "做过哪些项目", "项目经历")) {
            return LIST_PROJECTS;
        }
        if (containsAny(text, "会哪些技术", "熟悉什么", "专业技能", "技术能力", "技能")) {
            return SKILL_SUMMARY;
        }
        return GENERIC_KB_ANSWER;
    }

    public boolean isProjectIntent() {
        return this == LATEST_PROJECT || this == LIST_PROJECTS || this == COUNT_PROJECTS;
    }

    private static boolean containsAny(String value, String... needles) {
        return Arrays.stream(needles).anyMatch(value::contains);
    }
}
