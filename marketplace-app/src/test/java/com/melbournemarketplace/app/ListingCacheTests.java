package com.melbournemarketplace.app;

import static com.melbournemarketplace.app.ListingCache.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.melbournemarketplace.app.ListingCache.AbsenceCheck;
import com.melbournemarketplace.app.ListingCache.Content;
import com.melbournemarketplace.app.ListingCache.Lease;
import com.melbournemarketplace.app.ListingCache.Revision;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.GenericContainer;

class ListingCacheTests {
    private static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    private static ListingCache cache;
    private final UUID id = UUID.randomUUID();
    private final Revision revision = new Revision(id, 1, 2);
    private final String key = "v1:listing:public:" + id;

    @BeforeAll
    static void start() throws Exception {
        redis.withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withPublishAllPorts(false)
                .withPortBindings(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(6379))));
        redis.start();
        cache = new ListingCache("redis://127.0.0.1:" + redis.getMappedPort(6379), "",
                "redis://127.0.0.1:1", Duration.ofMillis(500));
    }

    @AfterAll
    static void stop() {
        if (cache != null) cache.close();
        redis.stop();
    }

    private String command(String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("redis-cli", "--raw"));
        command.addAll(List.of(args));
        var result = redis.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).isZero();
        return result.getStdout().strip();
    }

    private Content content(Revision target) {
        return new Content(target, "Desk", "Oak", UUID.randomUUID(), UUID.randomUUID(), "FIXED", 100L);
    }

    private Lease begin(ListingCache.Target target) {
        var result = cache.begin(target);
        assertThat(result).isInstanceOf(Lease.class);
        return (Lease) result;
    }

    @Test
    void optInNeverBorrowsAnAuthenticationConnection() throws Exception {
        String auth = "redis://127.0.0.1:6379";
        try (var disabled = new ListingCache("", "", auth, Duration.ofMillis(250))) {
            assertThat(disabled.read(revision)).isEqualTo(DISABLED);
            assertThat(disabled.begin(revision)).isEqualTo(DISABLED);
            assertThat(disabled.invalidate(id, 1)).isEqualTo(DISABLED);
        }
        assertThatThrownBy(() -> new ListingCache("redis://localhost:6379", "", auth, Duration.ofMillis(250)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void secondCheckFindsTheFillBetweenMissAndAcquisition() throws Exception {
        assertThat(cache.read(revision)).isEqualTo(MISS);
        var lease = begin(revision);
        assertThat(cache.begin(revision)).isEqualTo(BUSY);
        var desk = content(revision);
        assertThat(cache.fill(lease, desk)).isEqualTo(STORED);
        assertThat(cache.begin(revision)).isEqualTo(desk);
        assertThat(command("HEXISTS", key, "owner")).isEqualTo("0");
        assertThat(cache.read(new Revision(id, 2, 2))).isEqualTo(MISS);
        var renewed = new Revision(id, 1, 3);
        assertThat(cache.read(renewed)).isEqualTo(MISS);
        assertThat(cache.fill(begin(renewed), content(renewed))).isEqualTo(STORED);
        assertThat(cache.read(revision)).isEqualTo(STALE);
    }

    @ParameterizedTest
    @CsvSource({"1,2", "9007199254740991,9007199254740992", "9007199254740992,9007199254740993",
            "9223372036854775806,9223372036854775807", "10,9"})
    void invalidationUsesEveryBitOfTheReadVersion(long old, long incoming) throws Exception {
        var target = new Revision(id, Long.MAX_VALUE, old);
        var desk = content(target);
        assertThat(cache.fill(begin(target), desk)).isEqualTo(STORED);
        assertThat(cache.read(target)).isEqualTo(desk);
        assertThat(cache.invalidate(id, incoming)).isEqualTo(incoming > old ? ADVANCED : UNCHANGED);
        assertThat(command("HGET", key, "version")).isEqualTo(Long.toString(Math.max(old, incoming)));
        assertThat(command("HEXISTS", key, "payload")).isEqualTo(incoming > old ? "0" : "1");
        assertThat(cache.invalidate(id, Math.max(old, incoming))).isEqualTo(UNCHANGED);
        assertThat(cache.read(target)).isEqualTo(incoming > old ? STALE : desk);
    }

    @Test
    void expiryEvictionAndInvalidationAllFenceOldWriters() throws Exception {
        var expired = begin(revision);
        assertThat(Long.parseLong(command("HPTTL", key, "FIELDS", "1", "owner"))).isBetween(1L, 2000L);
        command("HPEXPIRE", key, "0", "FIELDS", "1", "owner");
        var next = begin(revision);
        assertThat(cache.fill(expired, content(revision))).isEqualTo(LOST);
        assertThat(cache.release(expired)).isEqualTo(LOST);
        assertThat(cache.begin(revision)).isEqualTo(BUSY);
        command("DEL", key);
        assertThat(cache.fill(next, content(revision))).isEqualTo(LOST);
        assertThat(command("EXISTS", key)).isEqualTo("0");
        var stale = begin(revision);
        assertThat(cache.invalidate(id, 3)).isEqualTo(ADVANCED);
        var newer = begin(new Revision(id, 2, 3));
        assertThat(cache.fill(stale, content(revision))).isEqualTo(LOST);
        assertThat(cache.release(stale)).isEqualTo(LOST);
        assertThat(cache.release(newer)).isEqualTo(RELEASED);
    }

    @Test
    void absenceIsExplicitAndCannotHideAPublishedVersion() throws Exception {
        var check = new AbsenceCheck(id);
        assertThat(cache.release(begin(check))).isEqualTo(RELEASED);
        assertThat(cache.read(check)).isEqualTo(MISS);
        var absent = begin(check);
        assertThat(cache.confirmMissing(absent)).isEqualTo(STORED);
        assertThat(cache.read(check)).isEqualTo(ABSENT);
        assertThat(cache.read(revision)).isEqualTo(MISS);
        assertThat(cache.invalidate(id, 2)).isEqualTo(ADVANCED);
        assertThat(cache.confirmMissing(absent)).isEqualTo(LOST);
        assertThat(cache.begin(check)).isEqualTo(STALE);
        var owner = begin(revision);
        assertThatThrownBy(() -> cache.confirmMissing(owner)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cache.fill(owner, content(new Revision(UUID.randomUUID(), 1, 2))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(cache.fill(owner, content(revision))).isEqualTo(STORED);
        assertThat(Long.parseLong(command("PTTL", key))).isBetween(1L, 60000L);
    }

    @Test
    void aLostFieldDeadlineCannotExtendTheCachedContent() throws Exception {
        var desk = content(revision);
        assertThat(cache.fill(begin(revision), desk)).isEqualTo(STORED);
        command("HPERSIST", key, "FIELDS", "1", "payload");
        assertThat(cache.read(revision)).isEqualTo(MISS);
        assertThat(cache.fill(begin(revision), desk)).isEqualTo(STORED);
        assertThat(cache.read(revision)).isEqualTo(desk);
    }

    @Test
    void anInFlightAbsenceCannotReplaceANewlyPublishedRevision() {
        var absent = begin(new AbsenceCheck(id));
        assertThat(cache.invalidate(id, 1)).isEqualTo(ADVANCED);
        var owner = begin(revision);
        assertThat(cache.confirmMissing(absent)).isEqualTo(LOST);
        var desk = content(revision);
        assertThat(cache.fill(owner, desk)).isEqualTo(STORED);
        assertThat(cache.confirmMissing(absent)).isEqualTo(LOST);
        assertThat(cache.read(revision)).isEqualTo(desk);
    }

    @Test
    void invalidBodiesCannotBecomeHitsAndAreRebuildable() throws Exception {
        var desk = content(revision);
        assertThat(cache.fill(begin(revision), desk)).isEqualTo(STORED);
        String valid = command("HGET", key, "payload");
        for (String wrong : List.of("{", valid.replace(id.toString(), UUID.randomUUID().toString()),
                valid.replace("\"readVersion\":2", "\"readVersion\":2.1"),
                valid.replaceFirst("\\{", "{\"sellerRisk\":true,"), valid + " {}")) {
            command("HSET", key, "payload", wrong);
            command("HPEXPIRE", key, "5000", "FIELDS", "1", "payload");
            assertThat(cache.read(revision)).isEqualTo(MISS);
            assertThat(cache.fill(begin(revision), desk)).isEqualTo(STORED);
        }
    }
}
