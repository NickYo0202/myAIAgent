package com.example.agentplatform.controller.rag;

import com.example.agentplatform.common.auth.CurrentUser;
import com.example.agentplatform.common.auth.CurrentUserContext;
import com.example.agentplatform.common.auth.UserRole;
import com.example.agentplatform.domain.rag.IngestJobAccepted;
import com.example.agentplatform.domain.rag.IngestJobStatus;
import com.example.agentplatform.domain.rag.IngestJobView;
import com.example.agentplatform.service.rag.DocumentIngestionService;
import com.example.agentplatform.service.rag.KnowledgeSnapshotRefresher;
import com.example.agentplatform.service.rag.RagRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import java.io.InputStream;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagIngestionApiTest {
    private final DocumentIngestionService ingestionService = mock(DocumentIngestionService.class);
    private final RagController controller = new RagController(
            mock(RagRuntime.class), ingestionService, mock(KnowledgeSnapshotRefresher.class), "");

    @BeforeEach
    void setUser() {
        CurrentUserContext.set(new CurrentUser("user-a", "tester", UserRole.USER));
    }

    @AfterEach
    void clearUser() {
        CurrentUserContext.clear();
    }

    @Test
    void manualAndUploadImportsReturnHttp202WithAcceptedJob() throws Exception {
        IngestJobAccepted accepted = new IngestJobAccepted(
                "job-1", "doc-1", "guide.md", IngestJobStatus.QUEUED);
        when(ingestionService.accept(
                eq("user-a"), eq("default"), eq("guide.md"), eq("text/markdown"),
                any(InputStream.class), eq(7L))).thenReturn(accepted);

        var manual = controller.ingest(new DocumentIngestRequest("guide.md", "content"));
        var upload = controller.upload(new MockMultipartFile(
                "file", "guide.md", "text/markdown", "content".getBytes()), "default");

        assertEquals(HttpStatus.ACCEPTED, manual.getStatusCode());
        assertEquals(HttpStatus.ACCEPTED, upload.getStatusCode());
        assertEquals("job-1", manual.getBody().data().jobId());
    }

    @Test
    void jobLookupAndReindexStayScopedToCurrentOwner() {
        Instant now = Instant.parse("2026-07-24T00:00:00Z");
        IngestJobView job = new IngestJobView(
                "job-1", "doc-1", "generation-1", "default", "user-a",
                IngestJobStatus.QUEUED, null, 0, 4, "", "", now, null,
                now, now, null, null);
        when(ingestionService.job("user-a", "job-1")).thenReturn(Optional.of(job));
        when(ingestionService.reindex("user-a", "doc-1")).thenReturn(
                new IngestJobAccepted("job-2", "doc-1", "guide.md", IngestJobStatus.QUEUED));

        assertEquals("job-1", controller.ingestJob("job-1").data().jobId());
        assertEquals(HttpStatus.ACCEPTED, controller.reindex("doc-1").getStatusCode());
        verify(ingestionService).job("user-a", "job-1");
        verify(ingestionService).reindex("user-a", "doc-1");
    }
}
