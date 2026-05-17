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

public class LocalEmbeddingModel implements EmbeddingModel {
    private static final int DIMENSIONS = 384;

    @Override
    public Vector embed(String text) {
        double[] vector = new double[DIMENSIONS];
        for (String token : Tokenizer.tokens(text)) {
            int hash = token.hashCode();
            int index = Math.floorMod(hash, DIMENSIONS);
            vector[index] += hash >= 0 ? 1.0 : -1.0;
        }
        return new Vector(vector);
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }
}
