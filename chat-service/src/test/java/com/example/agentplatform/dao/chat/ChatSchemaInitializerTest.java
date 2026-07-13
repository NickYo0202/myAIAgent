package com.example.agentplatform.dao.chat;

import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatSchemaInitializerTest {
    @Test
    void initializesEnterpriseSchemaWhileHoldingMysqlAdvisoryLock() {
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        when(mapper.acquireSchemaLock()).thenReturn(1);
        ChatSchemaInitializer initializer = new ChatSchemaInitializer(mapper);

        initializer.initialize();

        var order = inOrder(mapper);
        order.verify(mapper).acquireSchemaLock();
        order.verify(mapper).createSessionTable();
        order.verify(mapper).createMessageTable();
        order.verify(mapper).migrateSessionColumns();
        order.verify(mapper).migrateMessageColumns();
        order.verify(mapper).backfillMessageState();
        order.verify(mapper).backfillSessionState();
        order.verify(mapper).enforceMessageSequence();
        order.verify(mapper).createSessionArchiveIndex();
        order.verify(mapper).createMessageSequenceIndex();
        order.verify(mapper).createClientMessageIndex();
        order.verify(mapper).createArchiveTable();
        order.verify(mapper).createMessageStatusIndex();
        order.verify(mapper).createMessageReplyIndex();
        order.verify(mapper).createArchiveClientIndex();
        order.verify(mapper).createArchiveReplyIndex();
        order.verify(mapper).releaseSchemaLock();
    }
}
