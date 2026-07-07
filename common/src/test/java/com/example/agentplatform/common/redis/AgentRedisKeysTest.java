package com.example.agentplatform.common.redis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentRedisKeysTest {
    @Test
    void buildsStablePrefixedKeys() {
        AgentRedisKeys keys = new AgentRedisKeys("DEV");

        assertEquals("agent:dev:chat:session:s-1:recent", keys.chatRecent("s-1"));
        assertEquals("agent:dev:chat:stream:stream-1:owner", keys.chatStreamOwner("stream-1"));
        assertEquals("agent:dev:kb:version:default", keys.kbVersion("default"));
        assertTrue(keys.embedding("bge-small", "hello").startsWith("agent:dev:embedding:bge-small:"));
    }

    @Test
    void ttlJitterStaysInsideConfiguredRange() {
        for (int i = 0; i < 20; i++) {
            long seconds = AgentRedisTtl.ttl(100, 0.10).toSeconds();
            assertTrue(seconds >= 90 && seconds <= 110);
        }
        assertEquals(0, AgentRedisTtl.ttl(0, 0.10).toSeconds());
    }
}
