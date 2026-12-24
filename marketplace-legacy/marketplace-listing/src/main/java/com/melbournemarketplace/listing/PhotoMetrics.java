package com.melbournemarketplace.listing;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/** No per-seller or per-listing labels: they would be unbounded. */
@Component
class PhotoMetrics {
    private final MeterRegistry meters;
    private final AtomicLong storedBytes = new AtomicLong();

    PhotoMetrics(MeterRegistry meters) {
        this.meters = meters;
        Gauge.builder("marketplace.photos.bytes", storedBytes, AtomicLong::get).register(meters);
    }

    void storedBytes(long bytes) { storedBytes.set(bytes); }

    void upload(String outcome) { meters.counter("marketplace.photos.uploads", "outcome", outcome).increment(); }

    void gcDeleted(int photos) { meters.counter("marketplace.photos.gc.deleted").increment(photos); }
}
