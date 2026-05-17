package com.example.agentplatform.business.application.rag;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class RagRuntimeConfiguration {
    @Bean
    RagRuntime ragRuntime(RagMapper ragMapper, @Value("${rag.answer.mode:llm}") String answerMode, RagRedisCache redisCache) {
        return RagRuntime.fromEnv(ragMapper, answerMode, redisCache);
    }
}
