package com.example.agentplatform.dao.rag;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagIngestionSchemaManagerTest {
    @Test
    void addsLegacyOwnershipColumnsBeforeGenerationBackfill() {
        RagMapper ragMapper = mock(RagMapper.class);
        RagIngestionMapper ingestionMapper = mock(RagIngestionMapper.class);
        when(ragMapper.acquireSchemaLock()).thenReturn(1);

        new RagIngestionSchemaManager(ragMapper, ingestionMapper).initialize();

        InOrder order = inOrder(ragMapper, ingestionMapper);
        order.verify(ragMapper).addDocumentColumnIfMissing(
                "owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
        order.verify(ragMapper).addDocumentColumnIfMissing(
                "visibility", "VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'");
        order.verify(ragMapper).addChunkColumnIfMissing(
                "owner_user_id", "VARCHAR(128) NOT NULL DEFAULT 'legacy-user'");
        order.verify(ragMapper).addChunkColumnIfMissing(
                "visibility", "VARCHAR(32) NOT NULL DEFAULT 'PRIVATE'");
        order.verify(ingestionMapper).backfillLegacyGenerations();
    }
}
