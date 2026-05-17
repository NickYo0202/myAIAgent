package com.example.agentplatform.common.redis;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

public class AgentRedisTtl {
    private AgentRedisTtl() {
    }

    public static Duration ttl(long seconds, double jitterRatio) {
        if (seconds <= 0) {
            return Duration.ZERO;
        }
        double ratio = Math.max(0, Math.min(jitterRatio, 0.9));
        if (ratio == 0) {
            return Duration.ofSeconds(seconds);
        }
        long jitterRange = Math.max(1, Math.round(seconds * ratio));
        long offset = ThreadLocalRandom.current().nextLong(-jitterRange, jitterRange + 1);
        return Duration.ofSeconds(Math.max(1, seconds + offset));
    }
}
