package com.example.agentplatform.service.chat;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import com.example.agentplatform.common.web.ApiResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.redisson.api.RLock;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class QueryRewriteService {
    public String rewrite(String userQuery, List<ChatMessage> recentMessages, String summary) {
        if (userQuery == null || userQuery.isBlank()) {
            return "";
        }
        String query = userQuery.trim();
        if (!needsContext(query)) {
            return query;
        }
        String topic = latestTopic(recentMessages);
        if (topic.isBlank()) {
            topic = summary == null ? "" : summary.trim();
        }
        if (topic.isBlank()) {
            return query;
        }
        return trim(topic, 120) + "。当前追问：" + query;
    }

    private boolean needsContext(String query) {
        if (isStandaloneKnowledgeQuestion(query)) {
            return false;
        }
        List<String> signals = List.of("这个", "那个", "它", "继续", "还有", "上面", "刚才", "怎么配置", "怎么处理", "有什么风险");
        return query.length() <= 20 || signals.stream().anyMatch(query::contains);
    }

    private boolean isStandaloneKnowledgeQuestion(String query) {
        return containsAny(query, "最新的项目", "最近的项目", "有哪些项目", "项目有哪些", "几个项目", "多少个项目", "项目数量",
                "几段工作经历", "多少段工作", "几家公司", "工作经历数量", "电话", "手机", "联系方式", "邮箱", "会哪些技术", "熟悉什么", "专业技能");
    }

    private boolean containsAny(String value, String... needles) {
        return Arrays.stream(needles).anyMatch(value::contains);
    }

    private String latestTopic(List<ChatMessage> recentMessages) {
        if (recentMessages == null) {
            return "";
        }
        for (int i = recentMessages.size() - 1; i >= 0; i--) {
            ChatMessage message = recentMessages.get(i);
            if ("user".equals(message.role()) && message.content() != null && message.content().length() > 8) {
                return message.content();
            }
        }
        return "";
    }

    private String trim(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
