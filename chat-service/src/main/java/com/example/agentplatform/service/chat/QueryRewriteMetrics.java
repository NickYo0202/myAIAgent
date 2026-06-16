package com.example.agentplatform.service.chat;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class QueryRewriteMetrics {
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong changed = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong rewriteHit = new AtomicLong();
    private final AtomicLong retrievalTotal = new AtomicLong();
    private final AtomicLong retrievalSuccess = new AtomicLong();
    private final AtomicLong latencyTotalMs = new AtomicLong();

    public void recordRewrite(QueryRewriteResult result, boolean llmFailed) {
        total.incrementAndGet();
        latencyTotalMs.addAndGet(Math.max(0, result.latencyMs()));
        if (result.changed()) {
            changed.incrementAndGet();
        }
        if ("skipped".equals(result.strategy())) {
            skipped.incrementAndGet();
        }
        if (llmFailed) {
            failed.incrementAndGet();
        }
    }

    public void recordRetrieval(QueryRewriteResult result, boolean ragHit) {
        retrievalTotal.incrementAndGet();
        if (ragHit) {
            retrievalSuccess.incrementAndGet();
        }
        if (ragHit && result != null && result.changed()) {
            rewriteHit.incrementAndGet();
        }
    }

    public Map<String, Object> snapshot() {
        long totalValue = total.get();
        long changedValue = changed.get();
        long retrievalTotalValue = retrievalTotal.get();
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("rewrite_total", totalValue);
        values.put("rewrite_changed_total", changedValue);
        values.put("rewrite_skipped_total", skipped.get());
        values.put("rewrite_failed_total", failed.get());
        values.put("rewrite_hit_total", rewriteHit.get());
        values.put("rewrite_hit_rate", changedValue == 0 ? 0.0 : rewriteHit.get() * 1.0 / changedValue);
        values.put("retrieval_success_rate", retrievalTotalValue == 0 ? 0.0 : retrievalSuccess.get() * 1.0 / retrievalTotalValue);
        values.put("rewrite_latency_avg_ms", totalValue == 0 ? 0.0 : latencyTotalMs.get() * 1.0 / totalValue);
        return values;
    }
}
