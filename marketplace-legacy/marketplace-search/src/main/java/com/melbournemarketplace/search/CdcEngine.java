package com.melbournemarketplace.search;

import io.debezium.engine.DebeziumEngine;
import io.debezium.engine.format.Json;

import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Properties;
import java.util.concurrent.*;

/** Owns one ordered engine; no second engine is started in this process during rebuild. */
class CdcEngine implements AutoCloseable {
    private final DebeziumEngine<?> engine;
    private final CdcProgress progress;
    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "search-cdc"));
    private Future<?> task;

    CdcEngine(Properties config, CdcBatchConsumer consumer, CdcProgress progress) {
        this.progress = progress;
        engine =
                DebeziumEngine.create(Json.class)
                        .using(config)
                        .notifying(consumer)
                        .using(
                                (success, message, error) -> {
                                    if (!success && !progress.stopping) {
                                        progress.failure =
                                                error == null
                                                        ? new IllegalStateException(message)
                                                        : error;
                                        LoggerFactory.getLogger(CdcEngine.class)
                                                .error(
                                                        "CDC stopped; generation requires"
                                                                + " investigation: {}",
                                                        message,
                                                        progress.failure);
                                    }
                                })
                        .build();
    }

    void start() {
        task = executor.submit(engine);
    }

    boolean running() {
        return task != null && !task.isDone();
    }

    void check() {
        if (progress.failure != null)
            throw new IllegalStateException("CDC generation has failed", progress.failure);
        if (task != null && task.isDone() && !progress.stopping)
            throw new IllegalStateException("CDC generation is no longer running");
    }

    @Override
    public void close() throws IOException {
        progress.stopping = true;
        // A fatal completion has already closed Debezium; its close() is not idempotent.
        try {
            if (running() && progress.failure == null) engine.close();
        } finally {
            executor.shutdown();
        }
    }
}
