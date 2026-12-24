package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.*;

import io.debezium.engine.ChangeEvent;
import io.debezium.engine.DebeziumEngine;

import java.io.IOException;
import java.util.*;

class CdcBatchConsumer implements DebeziumEngine.ChangeConsumer<ChangeEvent<String, String>> {
    private final ObjectMapper json;
    private final CdcSnapshotMapper mapper;
    private final CdcBulkWriter writer;
    private final CdcProgress progress;
    private final String heartbeatTopic;

    CdcBatchConsumer(
            ObjectMapper json,
            CdcSnapshotMapper mapper,
            CdcBulkWriter writer,
            CdcProgress progress,
            String topicPrefix) {
        this.json = json;
        this.mapper = mapper;
        this.writer = writer;
        this.progress = progress;
        this.heartbeatTopic = "__debezium-heartbeat." + topicPrefix;
    }

    @Override
    public void handleBatch(
            List<ChangeEvent<String, String>> records,
            DebeziumEngine.RecordCommitter<ChangeEvent<String, String>> committer)
            throws InterruptedException {
        List<CdcDocument> docs = new ArrayList<>();
        long lsn = 0, controls = 0, markerLsn = 0, snapshotLsn = 0;
        boolean complete = false;
        String marker = null;
        try {
            for (var event : records) {
                if (event.destination().equals(heartbeatTopic)) {
                    controls++;
                    continue;
                }
                var envelope = json.readTree(event.value());
                var source = envelope.required("source");
                lsn = Math.max(lsn, source.path("lsn").asLong());
                String snapshot = source.path("snapshot").asText();
                if (snapshot.equals("true") || snapshot.equals("last"))
                    snapshotLsn = source.path("lsn").asLong();
                // A streamed envelope also proves completion after resuming a persisted offset.
                complete |= snapshot.equals("last") || snapshot.equals("false");
                String table = source.required("table").asText();
                if (!source.required("schema").asText().equals("public"))
                    throw new IllegalArgumentException("Unexpected CDC schema");
                if (table.equals("search_cdc_heartbeat")) {
                    controls++;
                    marker = envelope.path("after").path("marker").asText();
                    markerLsn = source.path("lsn").asLong();
                    continue;
                }
                if (!table.equals("listings"))
                    throw new IllegalArgumentException("Unexpected CDC table: " + table);
                if (!List.of("r", "c", "u").contains(envelope.required("op").asText()))
                    throw new IllegalArgumentException(
                            "Physical Listing DELETE/TRUNCATE is unsupported; rebuild required");
                docs.add(mapper.map(envelope.required("after")));
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("Invalid CDC envelope", exception);
        }
        writer.write(docs);
        // A later control record cannot move the offset past any unpersisted listing in this batch.
        for (var event : records) committer.markProcessed(event);
        committer.markBatchFinished();
        progress.acknowledgedLsn = Math.max(progress.acknowledgedLsn, lsn);
        if (marker != null && !progress.checkpoint.marker().equals(marker))
            progress.checkpoint = new CdcProgress.Checkpoint(marker, markerLsn);
        if (snapshotLsn > 0) progress.snapshotLsn = snapshotLsn;
        if (complete && !progress.snapshotComplete) {
            progress.snapshotComplete = true;
            org.slf4j.LoggerFactory.getLogger(CdcBatchConsumer.class)
                    .info(
                            "CDC snapshot complete/stream resumed: topic={} snapshotSourceLsn={}",
                            heartbeatTopic,
                            progress.snapshotLsn);
        }
        progress.processed.addAndGet(records.size());
        progress.controls.addAndGet(controls);
    }
}
