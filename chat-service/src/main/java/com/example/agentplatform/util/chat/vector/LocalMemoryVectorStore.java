package com.example.agentplatform.util.chat.vector;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import java.util.*;

import java.util.concurrent.ConcurrentHashMap;

public class LocalMemoryVectorStore implements MemoryVectorStore {
    private final Map<Long, LocalMemoryVector> vectors = new ConcurrentHashMap<>();

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        vectors.put(memory.id(), new LocalMemoryVector(memory, vector));
        return String.valueOf(memory.id());
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        return vectors.values().stream()
                .filter(item -> userId.equals(item.memory().userId()))
                .filter(item -> Objects.equals(scopeType, item.memory().scopeType()))
                .filter(item -> Objects.equals(scopeId, item.memory().scopeId()))
                .filter(item -> "ACTIVE".equals(item.memory().status())
                        || "DECAY".equals(item.memory().status())
                        || "PENDING_VECTOR".equals(item.memory().status()))
                .map(item -> new MemoryVectorHit(item.memory().id(), cosine(vector.values(), item.vector().values())))
                .filter(hit -> hit.score() > 0)
                .sorted(Comparator.comparingDouble(MemoryVectorHit::score).reversed())
                .limit(topK)
                .toList();
    }

    @Override
    public void delete(long memoryId) {
        vectors.remove(memoryId);
    }

    private double cosine(double[] left, double[] right) {
        if (left.length != right.length) {
            return 0;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }
}
