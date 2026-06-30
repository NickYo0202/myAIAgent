package com.example.agentplatform.domain.chat;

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

public record MemorySettingRequest(Boolean enableMemoryWrite, Boolean enableMemoryRecall, String userId) {
    public MemorySettingRequest(Boolean enableMemoryWrite, Boolean enableMemoryRecall) {
        this(enableMemoryWrite, enableMemoryRecall, null);
    }
}
