package com.example.agentplatform.util.chat.redis;

import com.example.agentplatform.controller.chat.*;
import com.example.agentplatform.service.chat.*;
import com.example.agentplatform.domain.chat.*;
import com.example.agentplatform.dao.chat.*;
import com.example.agentplatform.util.chat.*;
import com.example.agentplatform.util.chat.client.*;
import com.example.agentplatform.util.chat.embedding.*;
import com.example.agentplatform.util.chat.redis.*;
import com.example.agentplatform.util.chat.vector.*;

import org.redisson.api.RLock;

import org.springframework.stereotype.Component;

import java.util.Optional;

@Component

public record ChatLockAttempt(Optional<RLock> lock, boolean conflict) {
    static ChatLockAttempt locked(RLock lock) {
        return new ChatLockAttempt(Optional.of(lock), false);
    }

    static ChatLockAttempt conflicted() {
        return new ChatLockAttempt(Optional.empty(), true);
    }

    static ChatLockAttempt unlocked() {
        return new ChatLockAttempt(Optional.empty(), false);
    }
}
