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

public class LocalMemoryEmbeddingModel implements MemoryEmbeddingModel {
    private final int dimensions;

    public LocalMemoryEmbeddingModel(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public MemoryVector embed(String text) {
        double[] vector = new double[dimensions];
        for (String token : MemoryTokenizer.tokens(text)) {
            int hash = token.hashCode();
            vector[Math.floorMod(hash, dimensions)] += hash >= 0 ? 1.0 : -1.0;
        }
        return new MemoryVector(vector);
    }

    @Override
    public int dimensions() {
        return dimensions;
    }
}
