package com.example.agentplatform.util.chat.embedding;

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

public class FallbackMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final MemoryEmbeddingModel primary;
    private final MemoryEmbeddingModel fallback;

    public FallbackMemoryEmbeddingModel(MemoryEmbeddingModel primary, MemoryEmbeddingModel fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public MemoryVector embed(String text) {
        try {
            return primary.embed(text);
        } catch (Exception ignored) {
            return fallback.embed(text);
        }
    }

    @Override
    public int dimensions() {
        return primary.dimensions();
    }
}
