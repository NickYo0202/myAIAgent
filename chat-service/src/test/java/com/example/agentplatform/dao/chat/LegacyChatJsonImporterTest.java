package com.example.agentplatform.dao.chat;

import com.example.agentplatform.domain.chat.AppendChatMessageCommand;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LegacyChatJsonImporterTest {
    @TempDir
    Path tempDir;

    @Test
    void importsLegacyJsonOnceWithoutDeletingOrRewritingSourceFile() throws Exception {
        Path source = tempDir.resolve("sessions.json");
        String json = """
                [{"id":"s-1","userId":"u-1","title":"旧会话","summary":"旧摘要","messages":[
                  {"role":"user","content":"你好","tokenCount":1,"createTime":"2026-07-13T00:00:00Z"},
                  {"role":"assistant","content":"你好","tokenCount":1,"createTime":"2026-07-13T00:00:01Z"}
                ]}]
                """;
        Files.writeString(source, json);
        ChatSessionMapper mapper = mock(ChatSessionMapper.class);
        ChatPersistenceRepository repository = mock(ChatPersistenceRepository.class);
        when(mapper.countSessions()).thenReturn(0L);
        LegacyChatJsonImporter importer = new LegacyChatJsonImporter(mapper, repository, new ObjectMapper(), source);

        importer.importIfNeeded();

        verify(repository).ensureSession("s-1", "旧会话", "u-1");
        verify(repository, times(2)).appendCompleted(any(AppendChatMessageCommand.class));
        verify(mapper).updateImportedSummary("s-1", "旧摘要");
        assertTrue(Files.exists(source));
        org.junit.jupiter.api.Assertions.assertEquals(json, Files.readString(source));
    }
}
