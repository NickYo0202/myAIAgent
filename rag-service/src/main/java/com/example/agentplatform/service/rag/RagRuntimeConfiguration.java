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

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration

public class RagRuntimeConfiguration {
    @Bean
    public RagRuntime ragRuntime(RagMapper ragMapper,
                                 RagIngestionSchemaManager schemaManager,
                                 @Value("${rag.answer.mode:llm}") String answerMode,
                                 RagRedisCache redisCache) {
        schemaManager.initialize();
        return RagRuntime.fromEnv(ragMapper, answerMode, redisCache);
    }
}
