package com.melbournemarketplace.app;

import com.melbournemarketplace.common.OutboxSender;

final class RocketOutbox implements AutoCloseable {
    private final OutboxSender sender;

    RocketOutbox(OutboxSender sender, String names, String topic, int lookaheadSeconds) {
        this.sender = sender;
    }

    void start() {}

    OutboxSender.Batch dispatch(int limit) {
        return sender.dispatch(limit, body -> false);
    }

    @Override
    public void close() {}
}
