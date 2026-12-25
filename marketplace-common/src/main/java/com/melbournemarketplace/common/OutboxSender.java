package com.melbournemarketplace.common;

import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class OutboxSender {
    public record Batch(int claimed, int sent, int pending, int failed, int stale) {}

    @FunctionalInterface
    public interface Transport {
        boolean send(String envelope);
    }

    public Batch dispatch(int limit, Transport transport) {
        return new Batch(0, 0, 0, 0, 0);
    }

    public boolean replay(UUID event) {
        return false;
    }
}
