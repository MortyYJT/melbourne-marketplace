package com.melbournemarketplace.trade;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class OutboxMetrics {
    OutboxMetrics(JdbcTemplate jdbc,MeterRegistry registry) {
        // Evaluate on scrape, not on a background polling thread. No per-event cardinality.
        Gauge.builder("marketplace.outbox.pending",jdbc,j->j.queryForObject("SELECT count(*) FROM outbox WHERE status IN ('PENDING','SENDING')",Long.class)).register(registry);
        Gauge.builder("marketplace.outbox.failed",jdbc,j->j.queryForObject("SELECT count(*) FROM outbox WHERE status='FAILED'",Long.class)).register(registry);
        Gauge.builder("marketplace.outbox.oldest.age",jdbc,j->j.queryForObject("SELECT COALESCE(EXTRACT(EPOCH FROM clock_timestamp()-min(occurred_at)),0) FROM outbox WHERE status IN ('PENDING','SENDING')",Double.class)).baseUnit("seconds").register(registry);
    }
}
