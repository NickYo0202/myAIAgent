package com.example.agentplatform.util.chat.redis;

import java.util.concurrent.atomic.AtomicBoolean;

public class ChatSessionLease {
    private static final Runnable NOOP = () -> {
    };

    private final boolean conflict;
    private final Runnable refresher;
    private final Runnable releaser;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private ChatSessionLease(boolean conflict, Runnable refresher, Runnable releaser) {
        this.conflict = conflict;
        this.refresher = refresher == null ? NOOP : refresher;
        this.releaser = releaser == null ? NOOP : releaser;
    }

    public static ChatSessionLease acquired(Runnable refresher, Runnable releaser) {
        return new ChatSessionLease(false, refresher, releaser);
    }

    public static ChatSessionLease conflicted() {
        return new ChatSessionLease(true, NOOP, NOOP);
    }

    public static ChatSessionLease unlocked() {
        return new ChatSessionLease(false, NOOP, NOOP);
    }

    public boolean conflict() {
        return conflict;
    }

    public void refresh() {
        if (!conflict && !released.get()) {
            refresher.run();
        }
    }

    public void release() {
        if (!conflict && released.compareAndSet(false, true)) {
            releaser.run();
        }
    }
}
