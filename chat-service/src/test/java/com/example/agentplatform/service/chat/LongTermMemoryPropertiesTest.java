package com.example.agentplatform.service.chat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class LongTermMemoryPropertiesTest {
    @Test
    void bindsExtractorAndAsyncDefaults() {
        LongTermMemoryProperties properties = Binder.get(new MockEnvironment())
                .bindOrCreate("agent.memory", LongTermMemoryProperties.class);

        assertTrue(properties.extractor().enabled());
        assertEquals(15, properties.extractor().connectTimeoutSeconds());
        assertEquals(60, properties.extractor().readTimeoutSeconds());
        assertEquals("deepseek", properties.extractor().primaryProvider());
        assertEquals("qwen", properties.extractor().fallbackProvider());
        assertEquals("https://api.deepseek.com", properties.extractor().deepseek().baseUrl());
        assertEquals("deepseek-chat", properties.extractor().deepseek().model());
        assertEquals("", properties.extractor().deepseek().apiKey());
        assertEquals("memory-extract-", properties.async().threadNamePrefix());
        assertTrue(properties.async().coreSize() > 0);
        assertTrue(properties.async().maxSize() >= properties.async().coreSize());
    }

    @Test
    void bindsExtractorAndAsyncOverrides() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("agent.memory.extractor.enabled", "false")
                .withProperty("agent.memory.extractor.connect-timeout-seconds", "3")
                .withProperty("agent.memory.extractor.read-timeout-seconds", "9")
                .withProperty("agent.memory.extractor.primary-provider", "qwen")
                .withProperty("agent.memory.extractor.fallback-provider", "heuristic")
                .withProperty("agent.memory.extractor.qwen.api-key", "test-key")
                .withProperty("agent.memory.async.core-size", "2")
                .withProperty("agent.memory.async.max-size", "4")
                .withProperty("agent.memory.async.queue-capacity", "25")
                .withProperty("agent.memory.async.keep-alive-seconds", "30")
                .withProperty("agent.memory.async.thread-name-prefix", "memory-test-");

        LongTermMemoryProperties properties = Binder.get(environment)
                .bindOrCreate("agent.memory", LongTermMemoryProperties.class);

        assertFalse(properties.extractor().enabled());
        assertEquals(3, properties.extractor().connectTimeoutSeconds());
        assertEquals(9, properties.extractor().readTimeoutSeconds());
        assertEquals("qwen", properties.extractor().primaryProvider());
        assertEquals("heuristic", properties.extractor().fallbackProvider());
        assertEquals("test-key", properties.extractor().qwen().apiKey());
        assertEquals(2, properties.async().coreSize());
        assertEquals(4, properties.async().maxSize());
        assertEquals(25, properties.async().queueCapacity());
        assertEquals(30, properties.async().keepAliveSeconds());
        assertEquals("memory-test-", properties.async().threadNamePrefix());
    }
}
