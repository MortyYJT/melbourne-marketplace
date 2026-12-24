package com.melbournemarketplace.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.elasticsearch.client.RestClient;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.*;
import java.util.Comparator;

class CdcRuntime implements AutoCloseable {
    private final CdcSettings settings;
    private final JdbcTemplate db;
    private final SearchIndex indices;
    private final ObjectMapper json;
    private final ElasticsearchClient es;
    private final RestClient rest;
    private final CdcSnapshotMapper mapper;
    final CdcProgress progress;
    private CdcGeneration generation;
    private CdcEngine engine;

    CdcRuntime(
            CdcSettings settings,
            JdbcTemplate db,
            SearchIndex indices,
            ObjectMapper json,
            ElasticsearchClient es,
            RestClient rest,
            CdcSnapshotMapper mapper,
            CdcProgress progress) {
        this.settings = settings;
        this.db = db;
        this.indices = indices;
        this.json = json;
        this.es = es;
        this.rest = rest;
        this.mapper = mapper;
        this.progress = progress;
    }

    void start() throws IOException {
        generation = CdcGeneration.open(settings, db, indices, json);
        engine =
                new CdcEngine(
                        settings.engineProperties(),
                        new CdcBatchConsumer(
                                json,
                                mapper,
                                new CdcBulkWriter(rest, json, settings.index(), progress),
                                progress,
                                settings.prefix()),
                        progress);
        engine.start();
    }

    boolean running() {
        return engine != null && engine.running();
    }

    CdcRebuild operations() {
        return new CdcRebuild(settings, db, es, indices, mapper, json, engine, progress);
    }

    void retire() throws IOException {
        try (var owned = CdcGeneration.existing(settings, json)) {
            if (indices.admin().existsAlias(a -> a.name(SearchIndex.ALIAS)).value()
                    && indices.admin()
                            .getAlias(a -> a.name(SearchIndex.ALIAS))
                            .result()
                            .containsKey(settings.index()))
                throw new IllegalStateException(
                        "Cannot retire the generation used by the read alias");
            db.query(
                    "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE"
                            + " slot_name=?",
                    rs -> {},
                    settings.slot());
            indices.admin().delete(d -> d.index(settings.index()).ignoreUnavailable(true));
            try (var files = Files.walk(settings.directory())) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(file);
            }
        }
    }

    @Override
    public void close() throws IOException {
        try {
            if (engine != null) engine.close();
        } finally {
            if (generation != null) generation.close();
        }
    }
}
