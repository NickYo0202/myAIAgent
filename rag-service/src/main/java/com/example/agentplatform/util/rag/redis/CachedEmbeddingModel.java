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
    public int dimensions() {
        return delegate.dimensions();
    }
}
