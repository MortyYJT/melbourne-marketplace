package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.elasticsearch.client.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** One synchronous Bulk at a time; replaying a partially applied chunk is version-fenced. */
class CdcBulkWriter {
    static final int MAX_DOCS = 100, MAX_BYTES = 1024 * 1024;
    private final RestClient rest;
    private final ObjectMapper json;
    private final String index;
    private final CdcProgress progress;

    CdcBulkWriter(RestClient rest, ObjectMapper json, String index, CdcProgress progress) {
        this.rest = rest;
        this.json = json;
        this.index = index;
        this.progress = progress;
    }

    void write(List<CdcDocument> docs) throws InterruptedException {
        try {
            var buffer = new ByteArrayOutputStream();
            int count = 0;
            for (var doc : docs) {
                byte[] operation =
                        (json.writeValueAsString(
                                                Map.of(
                                                        "index",
                                                        Map.of(
                                                                "_index",
                                                                index,
                                                                "_id",
                                                                doc.id(),
                                                                "version",
                                                                doc.version(),
                                                                "version_type",
                                                                "external")))
                                        + "\n"
                                        + json.writeValueAsString(doc.body())
                                        + "\n")
                                .getBytes(StandardCharsets.UTF_8);
                if (operation.length > MAX_BYTES)
                    throw new IllegalArgumentException(
                            "CDC document exceeds the 1 MiB Bulk budget: " + doc.id());
                if (count == MAX_DOCS || buffer.size() + operation.length > MAX_BYTES) {
                    send(buffer.toByteArray(), count);
                    buffer.reset();
                    count = 0;
                }
                buffer.write(operation);
                count++;
            }
            if (count > 0) send(buffer.toByteArray(), count);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot serialize CDC snapshot", exception);
        }
    }

    private void send(byte[] bytes, int count) throws InterruptedException {
        long pause = 100;
        while (true) {
            if (progress.stopping || Thread.currentThread().isInterrupted())
                throw new InterruptedException();
            try {
                var request = new Request("POST", "/_bulk");
                request.setEntity(
                        new ByteArrayEntity(bytes, ContentType.create("application/x-ndjson")));
                progress.bulkRequests.incrementAndGet();
                var response = rest.performRequest(request);
                boolean retry = false;
                try (var input = response.getEntity().getContent()) {
                    var items = json.readTree(input).required("items");
                    if (items.size() != count) throw new IOException("Incomplete Bulk response");
                    for (var item : items) {
                        var result = item.required("index");
                        int status = result.required("status").intValue();
                        if (status >= 200 && status < 300) continue;
                        var error = result.path("error");
                        if (status == 409
                                && error.path("type")
                                        .asText()
                                        .equals("version_conflict_engine_exception")
                                && error.path("reason").asText().contains("higher or equal")) {
                            progress.superseded.incrementAndGet();
                            continue;
                        }
                        if (status == 429 || status >= 500) {
                            retry = true;
                            continue;
                        }
                        throw new IllegalStateException(
                                "CDC Bulk halted: status="
                                        + status
                                        + " type="
                                        + error.path("type").asText());
                    }
                }
                if (!retry) return;
            } catch (ResponseException exception) {
                int status = exception.getResponse().getStatusLine().getStatusCode();
                if (status != 429 && status < 500)
                    throw new IllegalStateException(
                            "CDC Bulk request rejected: " + status, exception);
            } catch (IOException exception) {
                // Unknown outcome: re-send the exact same IDs and versions, never ACK
                // speculatively.
            }
            progress.retries.incrementAndGet();
            Thread.sleep(pause);
            pause = Math.min(pause * 2, 5000);
        }
    }
}
