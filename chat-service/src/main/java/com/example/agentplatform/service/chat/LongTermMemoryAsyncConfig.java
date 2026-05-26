package com.example.agentplatform.service.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Configuration
public class LongTermMemoryAsyncConfig {
    public static final String MEMORY_EXTRACTOR_EXECUTOR = "longTermMemoryExtractorExecutor";
    private static final Logger log = LoggerFactory.getLogger(LongTermMemoryAsyncConfig.class);

    @Bean(MEMORY_EXTRACTOR_EXECUTOR)
    public Executor longTermMemoryExtractorExecutor(LongTermMemoryProperties properties) {
        LongTermMemoryProperties.Async async = properties.async();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, async.coreSize()));
        executor.setMaxPoolSize(Math.max(Math.max(1, async.coreSize()), async.maxSize()));
        executor.setQueueCapacity(Math.max(0, async.queueCapacity()));
        executor.setKeepAliveSeconds(Math.max(1, async.keepAliveSeconds()));
        executor.setThreadNamePrefix(blankToDefault(async.threadNamePrefix(), "memory-extract-"));
        executor.setRejectedExecutionHandler((task, pool) -> {
            log.warn("Long-term memory async task rejected, active={}, queued={}", pool.getActiveCount(), pool.getQueue().size());
            throw new RejectedExecutionException("Long-term memory async task rejected");
        });
        executor.initialize();
        return executor;
    }

    private String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
