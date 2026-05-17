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

public class FallbackMemoryVectorStore implements MemoryVectorStore {
    private final MemoryVectorStore primary;
    private final MemoryVectorStore fallback;

    public FallbackMemoryVectorStore(MemoryVectorStore primary, MemoryVectorStore fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector) {
        fallback.upsert(memory, vector);
        try {
            return primary.upsert(memory, vector);
        } catch (Exception ignored) {
            return String.valueOf(memory.id());
        }
    }

    @Override
    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK) {
        try {
            List<MemoryVectorHit> hits = primary.search(userId, scopeType, scopeId, vector, topK);
            if (!hits.isEmpty()) {
                return hits;
            }
        } catch (Exception ignored) {
        }
        return fallback.search(userId, scopeType, scopeId, vector, topK);
    }

    @Override
    public void delete(long memoryId) {
        try {
            primary.delete(memoryId);
        } finally {
            fallback.delete(memoryId);
        }
    }
}
