package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;

import java.nio.file.Path;

/** A separate JVM is forcibly killed after an ES write, without connector/offset-store close. */
public class CdcCrashWorker {
    public static void main(String[] args) throws Exception {
        var json =
                new ObjectMapper()
                        .findAndRegisterModules()
                        .disable(
                                com.fasterxml.jackson.databind.SerializationFeature
                                        .WRITE_DATES_AS_TIMESTAMPS);
        var settings =
                new CdcSettings(
                        args[0],
                        args[1],
                        Integer.parseInt(args[2]),
                        "listing_db",
                        "listing_search_cdc",
                        System.getenv("CDC_TEST_PASSWORD"),
                        Path.of(args[3]));
        var progress = new CdcProgress();
        try (var rest = RestClient.builder(HttpHost.create(args[4])).build();
                var engine =
                        new CdcEngine(
                                settings.engineProperties(),
                                new CdcBatchConsumer(
                                        json,
                                        new CdcSnapshotMapper(json, new Centroids()),
                                        new CdcBulkWriter(rest, json, settings.index(), progress),
                                        progress,
                                        settings.prefix()),
                                progress)) {
            engine.start();
            System.out.println("CDC_CHILD_READY");
            while (true) {
                engine.check();
                Thread.sleep(100);
            }
        }
    }
}
