package com.example.agentplatform.domain.rag;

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

public record ChunkHit(String chunkId, String docId, String kbId, String content, String source, String section, int page, int chunkIndex, double vectorScore, double keywordScore, double rerankScore) {
    public KnowledgeChunk toKnowledgeChunk() {
        return new KnowledgeChunk(chunkId, docId, kbId, source, "", section, page, chunkIndex, content, List.of(), Math.max(1, Tokenizer.tokens(content).size()), Map.of(), chunkId, "", rerankScore);
    }
}
