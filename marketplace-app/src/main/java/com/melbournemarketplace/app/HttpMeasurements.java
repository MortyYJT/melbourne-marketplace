package com.melbournemarketplace.app;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** Private to this application instance. Each series is cumulative until restart. */
@Component
final class HttpMeasurements implements AutoCloseable {
    enum Route { DETAIL, SEARCH, TRADE_WRITE, OTHER_READ, OTHER_WRITE, UNMAPPED }
    enum Outcome {
        SUCCESS, VALIDATION, CONFLICT, DENIED, NOT_FOUND, THROTTLED, CLIENT_ERROR,
        UNAVAILABLE, SERVER_ERROR, THROWN, OTHER
    }

    record Sample(Route route, Outcome outcome, long count, long totalNanos,
                  long le200, long le300, long le500, long overflow) {}

    private record Key(Route route, Outcome outcome) {}

    private final SimpleMeterRegistry registry;
    private final ConcurrentHashMap<Key, Timer> timers = new ConcurrentHashMap<>();

    HttpMeasurements() {
        this(Clock.SYSTEM);
    }

    HttpMeasurements(Clock clock) {
        registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    }

    private Timer create(Key key) {
        return Timer.builder("marketplace.http.duration")
                .tags("route", key.route().name(), "outcome", key.outcome().name())
                .serviceLevelObjectives(Duration.ofMillis(200), Duration.ofMillis(300), Duration.ofMillis(500))
                // SimpleMeterRegistry rotates buckets by default even though its timer count never resets.
                .distributionStatisticBufferLength(1)
                .distributionStatisticExpiry(Duration.ofNanos(Long.MAX_VALUE))
                .register(registry);
    }

    void record(Route route, Outcome outcome, long nanos) {
        var timer = timers.computeIfAbsent(new Key(route, outcome), this::create);
        // Keep a series' total and buckets consistent when a snapshot races a completed request.
        synchronized (timer) {
            timer.record(nanos, TimeUnit.NANOSECONDS);
        }
    }

    List<Sample> snapshot() {
        return timers.entrySet().stream().map(entry -> sample(entry.getKey(), entry.getValue())).toList();
    }

    private Sample sample(Key key, Timer timer) {
        synchronized (timer) {
            var histogram = timer.takeSnapshot();
            var buckets = histogram.histogramCounts();
            long le500 = (long) buckets[2].count();
            return new Sample(key.route(), key.outcome(), histogram.count(),
                    (long) histogram.total(TimeUnit.NANOSECONDS), (long) buckets[0].count(),
                    (long) buckets[1].count(), le500, histogram.count() - le500);
        }
    }

    @Override
    public void close() {
        registry.close();
    }
}
