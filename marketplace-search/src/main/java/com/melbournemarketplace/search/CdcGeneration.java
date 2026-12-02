package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.Map;

/** The manifest and OS file lock bind one process to one slot/index/offset generation. */
class CdcGeneration implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private CdcGeneration(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    static CdcGeneration open(
            CdcSettings s, JdbcTemplate db, SearchIndex indices, ObjectMapper json)
            throws IOException {
        Files.createDirectories(s.stateDirectory());
        boolean fresh = !Files.exists(s.directory());
        if (fresh) Files.createDirectory(s.directory());
        var channel =
                FileChannel.open(
                        s.directory().resolve("owner.lock"),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (RuntimeException failure) {
            channel.close();
            throw failure;
        }
        if (lock == null) {
            channel.close();
            throw new IllegalStateException("CDC generation already owned by another process");
        }
        var owned = new CdcGeneration(channel, lock);
        try {
            var identity =
                    Map.of(
                            "index",
                            s.index(),
                            "slot",
                            s.slot(),
                            "host",
                            s.host(),
                            "port",
                            Integer.toString(s.port()),
                            "database",
                            s.database());
            var manifest = s.directory().resolve("generation.json");
            if (fresh) {
                Files.write(
                        manifest, json.writeValueAsBytes(identity), StandardOpenOption.CREATE_NEW);
                indices.create(s.generation());
            } else {
                if (!json.readTree(Files.readAllBytes(manifest)).equals(json.valueToTree(identity)))
                    throw new IllegalStateException(
                            "CDC generation identity mismatch; rebuild required");
                if (!Files.exists(s.directory().resolve("offsets.dat"))
                        || Files.size(s.directory().resolve("offsets.dat")) == 0)
                    throw new IllegalStateException("CDC offset file missing; rebuild required");
                if (!indices.exists(s.index()))
                    throw new IllegalStateException("CDC index missing; rebuild required");
                if (db.queryForObject(
                                "SELECT count(*) FROM pg_replication_slots WHERE slot_name=?",
                                Integer.class,
                                s.slot())
                        != 1) throw new IllegalStateException("CDC slot missing; rebuild required");
            }
            return owned;
        } catch (IOException | RuntimeException failure) {
            owned.close();
            throw failure;
        }
    }

    static CdcGeneration existing(CdcSettings s, ObjectMapper json) throws IOException {
        var manifest = s.directory().resolve("generation.json");
        var identity =
                Map.of(
                        "index",
                        s.index(),
                        "slot",
                        s.slot(),
                        "host",
                        s.host(),
                        "port",
                        Integer.toString(s.port()),
                        "database",
                        s.database());
        if (!json.readTree(Files.readAllBytes(manifest)).equals(json.valueToTree(identity)))
            throw new IllegalStateException("CDC generation identity mismatch");
        var channel =
                FileChannel.open(s.directory().resolve("owner.lock"), StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (RuntimeException failure) {
            channel.close();
            throw failure;
        }
        if (lock == null) {
            channel.close();
            throw new IllegalStateException("Stop the old CDC process before retirement");
        }
        return new CdcGeneration(channel, lock);
    }

    @Override
    public void close() throws IOException {
        lock.release();
        channel.close();
    }
}
