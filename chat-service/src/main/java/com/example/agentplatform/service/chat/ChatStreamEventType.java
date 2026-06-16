package com.example.agentplatform.service.chat;

public enum ChatStreamEventType {
    META("meta"),
    TOKEN("token"),
    METRICS("metrics"),
    ERROR("error"),
    DONE("done");

    private final String eventName;

    ChatStreamEventType(String eventName) {
        this.eventName = eventName;
    }

    public String eventName() {
        return eventName;
    }
}
