package com.example.agentplatform.util.rag.redis;

import com.example.agentplatform.domain.rag.Vector;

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

import org.springframework.web.bind.annotation.*;

import java.util.*;

public class CachedEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel delegate;
    private final RagRedisCache cache;
    private final String modelName;

    public CachedEmbeddingModel(EmbeddingModel delegate, RagRedisCache cache, String modelName) {
        this.delegate = delegate;
        this.cache = cache;
        this.modelName = modelName == null || modelName.isBlank() ? "local" : modelName;
    }

    @Override
    public Vector embed(String text) {
        Optional<Vector> cached = cache.getEmbedding(modelName, text);
        if (cached.isPresent()) {
            return cached.get();
        }
        Vector vector = delegate.embed(text);
        cache.putEmbedding(modelName, text, vector);
        return vector;
    }

    @Override
    public List<Vector> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<Vector> result = new ArrayList<>(Collections.nCopies(texts.size(), null));
        List<String> missingTexts = new ArrayList<>();
        List<Integer> missingIndexes = new ArrayList<>();
        for (int index = 0; index < texts.size(); index++) {
            Optional<Vector> cached = cache.getEmbedding(modelName, texts.get(index));
            if (cached.isPresent()) {
                result.set(index, cached.get());
            } else {
                missingIndexes.add(index);
                missingTexts.add(texts.get(index));
            }
        }
        if (!missingTexts.isEmpty()) {
            List<Vector> embedded = delegate.embedBatch(missingTexts);
            if (embedded.size() != missingTexts.size()) {
                throw new IllegalStateException("Embedding 批次返回数量不一致。");
            }
            for (int index = 0; index < embedded.size(); index++) {
                int target = missingIndexes.get(index);
                Vector vector = embedded.get(index);
                result.set(target, vector);
                cache.putEmbedding(modelName, texts.get(target), vector);
            }
        }
        return List.copyOf(result);
    }

    @Override
    public boolean supportsExactTokenCounts() {
        return delegate.supportsExactTokenCounts();
    }

    @Override
    public List<Integer> tokenCounts(List<String> texts) {
        return delegate.tokenCounts(texts);
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }
}
