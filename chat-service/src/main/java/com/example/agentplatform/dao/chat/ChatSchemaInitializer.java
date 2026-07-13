package com.example.agentplatform.dao.chat;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ChatSchemaInitializer {
    private final ChatSessionMapper mapper;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public ChatSchemaInitializer(ChatSessionMapper mapper, PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    ChatSchemaInitializer(ChatSessionMapper mapper) {
        this.mapper = mapper;
        this.transactionTemplate = null;
    }

    @PostConstruct
    public void initialize() {
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(ignored -> initializeWithLock());
        } else {
            initializeWithLock();
        }
    }

    private void initializeWithLock() {
        if (mapper.acquireSchemaLock() != 1) {
            throw new IllegalStateException("failed to acquire chat schema lock");
        }
        try {
            mapper.createSessionTable();
            mapper.createMessageTable();
            mapper.migrateSessionColumns();
            mapper.migrateMessageColumns();
            mapper.backfillMessageState();
            mapper.backfillSessionState();
            mapper.enforceMessageSequence();
            idempotent(mapper::createSessionArchiveIndex);
            idempotent(mapper::createMessageSequenceIndex);
            idempotent(mapper::createClientMessageIndex);
            mapper.createArchiveTable();
            idempotent(mapper::createMessageStatusIndex);
            idempotent(mapper::createMessageReplyIndex);
            idempotent(mapper::createArchiveClientIndex);
            idempotent(mapper::createArchiveReplyIndex);
        } finally {
            mapper.releaseSchemaLock();
        }
    }

    private void idempotent(Runnable migration) {
        try {
            migration.run();
        } catch (RuntimeException exception) {
            String message = String.valueOf(exception.getMessage()).toLowerCase();
            if (!message.contains("duplicate key name") && !message.contains("already exists")) {
                throw exception;
            }
        }
    }
}
