package com.example.agentplatform.service.rag;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'${rag.role:all}' == 'worker' || '${rag.role:all}' == 'all'")
public class DocumentIngestionWorkerScheduler {
    private final DocumentIngestionWorker worker;
    private final LegacyChunkMigrationService legacyMigration;

    public DocumentIngestionWorkerScheduler(DocumentIngestionWorker worker,
                                            LegacyChunkMigrationService legacyMigration) {
        this.worker = worker;
        this.legacyMigration = legacyMigration;
    }

    @Scheduled(fixedDelayString = "${rag.ingestion.poll-delay-ms:1000}")
    public void consume() {
        worker.consumeOnce();
    }

    @Scheduled(fixedDelayString = "${rag.ingestion.recovery-delay-ms:5000}")
    public void recover() {
        worker.recoverQueuedJobs();
    }

    @Scheduled(fixedDelayString = "${rag.ingestion.cleanup-delay-ms:60000}")
    public void cleanup() {
        worker.cleanupRetiredGenerations();
    }

    @Scheduled(fixedDelayString = "${rag.ingestion.legacy-migration-delay-ms:60000}")
    public void migrateLegacyChunks() {
        legacyMigration.migrateOnce();
    }
}
