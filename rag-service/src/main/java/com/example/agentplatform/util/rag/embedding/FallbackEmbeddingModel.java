package com.example.agentplatform.util.rag.embedding;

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

public class FallbackEmbeddingModel implements EmbeddingModel {
    private final EmbeddingModel primary;
    private final EmbeddingModel fallback;

    public FallbackEmbeddingModel(EmbeddingModel primary, EmbeddingModel fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public Vector embed(String text) {
        try {
            return primary.embed(text);
        } catch (Exception ignored) {
            return fallback.embed(text);
        }
    }

    @Override
    public List<Vector> embedBatch(List<String> texts) {
        try {
            return primary.embedBatch(texts);
        } catch (Exception ignored) {
            return fallback.embedBatch(texts);
        }
    }

    @Override
    public int dimensions() {
        return primary.dimensions();
    }
}
