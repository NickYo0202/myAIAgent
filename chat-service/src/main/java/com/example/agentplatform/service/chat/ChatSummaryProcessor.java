package com.example.agentplatform.service.chat;

import com.example.agentplatform.dao.chat.ChatPersistenceRepository;
import com.example.agentplatform.domain.chat.ChatMessage;
import com.example.agentplatform.domain.chat.ChatSessionState;
import com.example.agentplatform.domain.chat.ChatSummaryTask;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
public class ChatSummaryProcessor {
    private final ChatPersistenceRepository repository;
    private final RollingChatSummaryGenerator generator;

    public ChatSummaryProcessor(ChatPersistenceRepository repository, RollingChatSummaryGenerator generator) {
        this.repository = repository;
        this.generator = generator;
    }

    public boolean process(ChatSummaryTask task) {
        Optional<ChatSessionState> optionalState = repository.findSession(task.sessionId());
        if (optionalState.isEmpty()) {
            return true;
        }
        ChatSessionState state = optionalState.get();
        if (state.summaryUpToSequence() >= task.upToSequence()) {
            return true;
        }
        List<ChatMessage> messages = repository.messagesForSummary(task, state.summaryUpToSequence());
        String summary = generator.generate(state.summary(), messages);
        return repository.completeSummary(task, state.version(), summary);
    }
}
