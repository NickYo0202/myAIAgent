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

public interface MemoryVectorStore {
    public String upsert(LongTermMemoryRecord memory, MemoryVector vector);

    public List<MemoryVectorHit> search(String userId, String scopeType, String scopeId, MemoryVector vector, int topK);

    public void delete(long memoryId);
}
