package com.melbournemarketplace.search;

import jakarta.validation.constraints.*;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.nio.file.Path;
import java.util.Properties;

@Validated
@ConfigurationProperties("marketplace.cdc")
record CdcSettings(
        @Pattern(regexp = "[a-z][a-z0-9]{0,31}") @NotBlank String generation,
        @NotBlank String host,
        @Min(1) @Max(65535) int port,
        @NotBlank String database,
        @NotBlank String username,
        @NotBlank String password,
        @NotNull Path stateDirectory) {
    String index() {
        return "listings-v1-" + generation;
    }

    String slot() {
        return "marketplace_search_" + generation;
    }

    String prefix() {
        return "marketplace_" + generation;
    }

    String jdbcUrl() {
        return "jdbc:postgresql://" + host + ":" + port + "/" + database;
    }

    Path directory() {
        return stateDirectory.resolve(generation);
    }

    Properties engineProperties() {
        Properties p = new Properties();
        p.setProperty("name", prefix());
        p.setProperty("connector.class", "io.debezium.connector.postgresql.PostgresConnector");
        p.setProperty("database.hostname", host);
        p.setProperty("database.port", Integer.toString(port));
        p.setProperty("database.dbname", database);
        p.setProperty("database.user", username);
        p.setProperty("database.password", password);
        p.setProperty("topic.prefix", prefix());
        p.setProperty("plugin.name", "pgoutput");
        p.setProperty("slot.name", slot());
        p.setProperty("publication.name", "marketplace_search");
        p.setProperty("publication.autocreate.mode", "disabled");
        p.setProperty("slot.drop.on.stop", "false");
        p.setProperty("table.include.list", "public.listings,public.search_cdc_heartbeat");
        p.setProperty("snapshot.mode", "initial");
        p.setProperty("offset.storage", "org.apache.kafka.connect.storage.FileOffsetBackingStore");
        p.setProperty(
                "offset.storage.file.filename", directory().resolve("offsets.dat").toString());
        p.setProperty("offset.flush.interval.ms", "1000");
        p.setProperty("status.update.interval.ms", "1000");
        p.setProperty("heartbeat.interval.ms", "10000");
        p.setProperty(
                "heartbeat.action.query",
                "UPDATE public.search_cdc_heartbeat SET touched_at=clock_timestamp() WHERE id=1");
        p.setProperty("converter.schemas.enable", "false");
        p.setProperty("tombstones.on.delete", "false");
        p.setProperty("skipped.operations", "none");
        p.setProperty("record.processing.threads", "1");
        p.setProperty("record.processing.order", "ORDERED");
        p.setProperty("max.batch.size", "100");
        p.setProperty("max.queue.size", "400");
        p.setProperty("max.queue.size.in.bytes", "4194304");
        p.setProperty("poll.interval.ms", "100");
        p.setProperty("snapshot.fetch.size", "100");
        return p;
    }
}
