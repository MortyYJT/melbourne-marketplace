package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.melbournemarketplace.common.Ids;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.api.RTopic;
import org.redisson.api.listener.StatusListener;
import org.redisson.client.RedisException;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class ListingCacheProtocolTests extends ListingInfrastructureTest {
    @Autowired ListingDetailCache cache;
    @MockitoSpyBean ListingCacheStore store;
    @MockitoSpyBean ListingMapper listings;
    @Autowired RedissonClient redis;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    UUID fixture() {
        var id = Ids.newId();
        listings.insert(id, Ids.newId(), new ListingInput("Desk", "Used desk", "furniture", ListingInput.Condition.GOOD,
                100L, List.of("demo/desk.jpg"), "Carlton"));
        jdbc.update("UPDATE listings SET status='AVAILABLE',tradability_version=1 WHERE id=?", id);
        return id;
    }
    long revision(UUID id) { return jdbc.queryForObject("SELECT read_version FROM listings WHERE id=?", Long.class, id); }
    @SuppressWarnings("unchecked")
    Cache<UUID, Object> local(ListingDetailCache instance) {
        Object target = AopTestUtils.getUltimateTargetObject(instance);
        return (Cache<UUID, Object>) ReflectionTestUtils.getField(target, "local");
    }
    void warm(ListingDetailCache instance, UUID id) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            instance.get(id, null);
            assertThat(local(instance).getIfPresent(id)).isNotNull();
        });
    }

    @Test
    void staleFillsCannotOverwriteNewerRevisionsOrRecreateEvictedFences() throws Exception {
        var id = fixture();
        var token = store.begin(id);
        var old = listings.find(id);
        jdbc.update("UPDATE listings SET title='New title' WHERE id=?", id);
        store.invalidate(id, revision(id));
        assertThat(store.fill(old, token)).isZero();
        var fresh = store.begin(id);
        assertThat(store.fill(old, fresh)).isZero();
        assertThat(store.fill(listings.find(id), fresh)).isGreaterThan(System.nanoTime());
        var hash = redis.<String, String>getMap(ListingCacheStore.key(id), StringCodec.INSTANCE);
        assertThat(Long.parseLong(hash.get("expiresAt")) - fresh.begunAt()).isBetween(4000L, 5000L);
        hash.put("begunAt", Long.toString(fresh.begunAt() - 3000));
        assertThat(store.fill(listings.find(id), fresh)).isZero();
        redis.getKeys().delete(ListingCacheStore.key(id));
        assertThat(store.fill(listings.find(id), fresh)).isZero();
        store.begin(id);
        assertThat(store.fill(listings.find(id), fresh)).isZero();
    }

    @Test
    void equalVersionInvalidationPublishesWithoutRemovingTheCurrentPayload() throws Exception {
        var messages = new LinkedBlockingQueue<String>();
        var topic = redis.getTopic(ListingDetailCache.CHANNEL, StringCodec.INSTANCE);
        int listener = topic.addListener(String.class, (channel, message) -> messages.add(message));
        try {
            var id = fixture();
            var listing = listings.find(id);
            var token = store.begin(id);
            assertThat(store.fill(listing, token)).isPositive();
            store.invalidate(id, listing.readVersion());
            String message = messages.poll(2, TimeUnit.SECONDS);
            assertThat(message).isNotNull();
            assertThat(json.readTree(message).path("listingId").asText()).isEqualTo(id.toString());
            assertThat(json.readTree(message).path("readVersion").asLong()).isEqualTo(listing.readVersion());
            assertThat(store.get(id).listing().title()).isEqualTo("Desk");
        } finally { topic.removeListener(listener); }
    }

    @Test
    void everyInstanceClearsItsL1OnPubSubRatherThanWaitingForExpiry() throws Exception {
        var id = fixture();
        try (var second = new ListingDetailCache(redis, json, listings, store)) {
            warm(cache, id); warm(second, id);
            // Extend only the test entries so a passing assertion proves pub/sub, not the 1 s TTL.
            local(cache).policy().expireVariably().orElseThrow().setExpiresAfter(id, Duration.ofMinutes(1));
            local(second).policy().expireVariably().orElseThrow().setExpiresAfter(id, Duration.ofMinutes(1));
            jdbc.update("UPDATE listings SET title='New title' WHERE id=?", id);
            store.invalidate(id, revision(id));
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(local(cache).getIfPresent(id)).isNull();
                assertThat(local(second).getIfPresent(id)).isNull();
            });
            assertThat(cache.get(id, null).title()).isEqualTo("New title");
            assertThat(second.get(id, null).title()).isEqualTo("New title");
        }
    }

    @Test
    void invalidationDuringCompletionCannotResurrectAnL1Placeholder() throws Exception {
        warm(cache, fixture());
        var id = fixture();
        var filled = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        doAnswer(invocation -> {
            long deadline = (long) invocation.callRealMethod();
            filled.countDown();
            assertThat(finish.await(15, TimeUnit.SECONDS)).isTrue();
            return deadline;
        }).when(store).fill(argThat(listing -> listing.id().equals(id)), any());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var read = executor.submit(() -> cache.get(id, null));
            try {
                assertThat(filled.await(15, TimeUnit.SECONDS)).isTrue();
                jdbc.update("UPDATE listings SET title='New title' WHERE id=?", id);
                store.invalidate(id, revision(id));
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(local(cache).getIfPresent(id)).isNull());
            } finally { finish.countDown(); }
            assertThat(read.get(5, TimeUnit.SECONDS).title()).isEqualTo("Desk");
            assertThat(local(cache).getIfPresent(id)).isNull();
            assertThat(cache.get(id, null).title()).isEqualTo("New title");
        }
    }

    @Test
    void singleFlightSharesOneDatabaseLoad() throws Exception {
        warm(cache, fixture());
        var id = fixture();
        var follower = new AtomicReference<Thread>();
        clearInvocations(listings);
        try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var executor = Executors.newFixedThreadPool(2)) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.createStatement()) { lock.execute("LOCK TABLE listings IN ACCESS EXCLUSIVE MODE"); }
            var first = executor.submit(() -> cache.get(id, null));
            java.util.concurrent.Future<Listing> second;
            try {
                // A real blocked SELECT establishes that the first loader is in flight.
                await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE 'SELECT % FROM listings WHERE id=%'", Integer.class) == 1);
                second = executor.submit(() -> { follower.set(Thread.currentThread()); return cache.get(id, null); });
                await().atMost(Duration.ofSeconds(15)).until(() -> follower.get() != null && follower.get().getState() == Thread.State.WAITING);
                verify(listings, times(1)).find(id);
            } finally { blocker.commit(); }
            assertThat(first.get(5, TimeUnit.SECONDS).title()).isEqualTo("Desk");
            assertThat(second.get(5, TimeUnit.SECONDS).title()).isEqualTo("Desk");
        }
        verify(listings, times(1)).find(id);
    }

    @Test
    void reconnectClearsL1BeforeResumingSubscription() throws Exception {
        var id = fixture();
        warm(cache, id);
        local(cache).policy().expireVariably().orElseThrow().setExpiresAfter(id, Duration.ofMinutes(1));
        var result = REDIS.execInContainer("redis-cli", "CLIENT", "KILL", "TYPE", "pubsub");
        assertThat(result.getExitCode()).isZero();
        assertThat(Integer.parseInt(result.getStdout().trim())).isPositive();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(local(cache).getIfPresent(id)).isNull());
        assertThat(cache.get(id, null).title()).isEqualTo("Desk");
    }

    @Test
    void mutexLosersReadDatabaseWithoutRotatingTheWinnersToken() throws Exception {
        warm(cache, fixture());
        var id = fixture();
        var token = store.begin(id);
        var lock = redis.getLock("listing:rebuild:{" + id + "}");
        lock.lock(5, TimeUnit.SECONDS);
        clearInvocations(store);
        try (var executor = Executors.newSingleThreadExecutor()) {
            assertThat(executor.submit(() -> cache.get(id, null)).get(3, TimeUnit.SECONDS).title()).isEqualTo("Desk");
            verify(store, never()).begin(id);
            verify(store, never()).fill(any(), any());
            assertThat(redis.getMap(ListingCacheStore.key(id), StringCodec.INSTANCE).get("token")).isEqualTo(token.token());
            assertThat(local(cache).getIfPresent(id)).isNull();
        } finally { if (lock.isHeldByCurrentThread()) lock.unlock(); }
    }

    @Test
    void rebuildLockEvictedBeforeUnlockStillReturnsTheListing() {
        var id = fixture();
        var evicted = new AtomicBoolean();
        var client = spy(redis);
        doAnswer(invocation -> {
            RLock lock = spy((RLock) invocation.callRealMethod());
            // allkeys-lru can evict the lock key after isHeldByCurrentThread() and before unlock().
            doAnswer(unlock -> {
                evicted.set(redis.getKeys().delete(lock.getName()) == 1);
                return unlock.callRealMethod();
            }).when(lock).unlock();
            return lock;
        }).when(client).getLock(anyString());
        try (var instance = new ListingDetailCache(client, json, listings, store)) {
            assertThat(instance.get(id, null).title()).isEqualTo("Desk");
        }
        assertThat(evicted).isTrue();
        assertThat(store.get(id)).isNotNull(); // The rebuild still filled L2 before the unlock.
    }

    @Test
    void anonymousMissingEntriesAreLocalOnlyAndAuthenticatedReadsBypassThem() {
        warm(cache, fixture());
        var id = Ids.newId();
        cache.get(id, null); cache.get(id, null);
        clearInvocations(listings);
        assertThat(cache.get(id, null)).isNull();
        verify(listings, never()).find(id);
        assertThat(store.get(id)).isNull();
        cache.get(id, Ids.newId());
        verify(listings).find(id);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(local(cache).getIfPresent(id)).isNull());
    }

    @Test
    void failedSubscriptionIsThrottledAndDoesNotRetainL1Entries() throws Exception {
        var id = fixture();
        store.get(id);
        var client = spy(redis);
        var topic = mock(RTopic.class);
        doReturn(topic).when(client).getTopic(ListingDetailCache.CHANNEL, StringCodec.INSTANCE);
        doReturn(new CompletableFutureWrapper<Integer>(new RedisException("injected subscription failure")))
                .when(topic).addListenerAsync(any(StatusListener.class));
        try (var instance = new ListingDetailCache(client, json, listings, store)) {
            for (int i = 0; i < 5; i++) {
                assertThat(instance.get(id, null).title()).isEqualTo("Desk");
                assertThat(local(instance).getIfPresent(id)).isNull();
            }
            assertThat(store.get(id)).isNotNull();
            verify(topic, times(1)).addListenerAsync(any(StatusListener.class));
        }
    }

    @Test
    void pausedRedisDoesNotSerializeDistinctMissesBehindSubscription() throws Exception {
        var singleId = fixture();
        var ids = java.util.stream.IntStream.range(0, 10).mapToObj(i -> fixture()).toList();
        store.get(Ids.newId()); // Initialize the real lazy Redis client before pausing it.
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try (var single = new ListingDetailCache(redis, json, listings, store);
             var parallel = new ListingDetailCache(redis, json, listings, store);
             var executor = Executors.newFixedThreadPool(10)) {
            long started = System.nanoTime();
            assertThat(single.get(singleId, null).title()).isEqualTo("Desk");
            long singleNanos = System.nanoTime() - started;
            var ready = new CountDownLatch(10);
            var start = new CountDownLatch(1);
            var reads = ids.stream().map(id -> executor.submit(() -> {
                ready.countDown(); start.await(); return parallel.get(id, null);
            })).toList();
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            started = System.nanoTime();
            start.countDown();
            for (var read : reads) assertThat(read.get(8, TimeUnit.SECONDS).title()).isEqualTo("Desk");
            long parallelNanos = System.nanoTime() - started;
            System.out.println("CACHE paused Redis: singleMs=" + TimeUnit.NANOSECONDS.toMillis(singleNanos)
                    + " tenConcurrentMs=" + TimeUnit.NANOSECONDS.toMillis(parallelNanos));
            // Serialized behind one subscription the ten reads would take about ten times as long.
            assertThat(parallelNanos).isLessThan(5 * singleNanos);
            for (var id : ids) assertThat(local(parallel).getIfPresent(id)).isNull();
        } finally { docker.unpauseContainerCmd(REDIS.getContainerId()).exec(); }
    }

    @Test
    void mutexLoserRechecksL2BeforeReadingDatabase() throws Exception {
        warm(cache, fixture());
        var id = fixture();
        var listing = listings.find(id);
        var token = store.begin(id);
        var lock = redis.getLock("listing:rebuild:{" + id + "}");
        var missed = new CountDownLatch(1);
        var winnerFilled = new CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            if (first.getAndSet(false)) {
                missed.countDown();
                assertThat(winnerFilled.await(15, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }).when(store).get(id);
        lock.lock(5, TimeUnit.SECONDS);
        clearInvocations(listings, store);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var read = executor.submit(() -> cache.get(id, null));
            try {
                assertThat(missed.await(15, TimeUnit.SECONDS)).isTrue();
                store.fill(listing, token);
            } finally { winnerFilled.countDown(); }
            assertThat(read.get(3, TimeUnit.SECONDS).title()).isEqualTo("Desk");
            verify(store, times(2)).get(id);
            verify(store, never()).begin(id);
            verify(store, times(1)).fill(any(), any()); // Only the winner above fills.
            verify(listings, never()).find(id);
        } finally { if (lock.isHeldByCurrentThread()) lock.unlock(); }
    }

    @Test
    void singleFlightFollowersReceiveTheOriginalRuntimeFailure() throws Exception {
        warm(cache, fixture());
        var id = fixture();
        var loading = new CountDownLatch(1);
        var fail = new CountDownLatch(1);
        var follower = new AtomicReference<Thread>();
        var failure = new IllegalArgumentException("injected loader failure");
        doAnswer(invocation -> {
            loading.countDown();
            assertThat(fail.await(15, TimeUnit.SECONDS)).isTrue();
            throw failure;
        }).when(listings).find(id);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var leader = executor.submit(() -> cache.get(id, null));
            try {
                assertThat(loading.await(15, TimeUnit.SECONDS)).isTrue();
                var waiting = executor.submit(() -> { follower.set(Thread.currentThread()); return cache.get(id, null); });
                await().atMost(Duration.ofSeconds(15)).until(() -> follower.get() != null && follower.get().getState() == Thread.State.WAITING);
                fail.countDown();
                assertThatThrownBy(() -> leader.get(3, TimeUnit.SECONDS)).hasCause(failure);
                assertThatThrownBy(() -> waiting.get(3, TimeUnit.SECONDS)).hasCause(failure);
            } finally { fail.countDown(); }
        }
    }

    @Test
    void cacheLoadsSuspendAnEarlierRepeatableReadSnapshot() {
        var id = fixture();
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("SELECT title FROM listings WHERE id=?", String.class, id)).isEqualTo("Desk");
            try (var other = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var update = other.prepareStatement("UPDATE listings SET title='After snapshot' WHERE id=?")) {
                update.setObject(1, id); update.executeUpdate();
            } catch (java.sql.SQLException exception) { throw new AssertionError(exception); }
            assertThat(jdbc.queryForObject("SELECT title FROM listings WHERE id=?", String.class, id)).isEqualTo("Desk");
            assertThat(cache.get(id, null).title()).isEqualTo("After snapshot");
        });
    }
}
