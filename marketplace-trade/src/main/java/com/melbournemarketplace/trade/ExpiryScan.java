package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="marketplace.trade.expiry-scan.enabled",matchIfMissing=true)
class ExpiryScan {
    private static final Logger LOG=LoggerFactory.getLogger(ExpiryScan.class);
    private final ExpiryMapper database;
    private final ExpiryService expiry;
    private final MeterRegistry meters;
    ExpiryScan(ExpiryMapper database,ExpiryService expiry,MeterRegistry meters) {this.database=database;this.expiry=expiry;this.meters=meters;}
    @Scheduled(fixedRateString="${marketplace.trade.expiry-scan.interval:60s}",
               initialDelayString="${marketplace.trade.expiry-scan.interval:60s}")
    public int scan() {
        int expired=0;
        // No outer transaction/row locks: each call through the service proxy commits independently.
        for (var candidate:database.candidates(database.now())) {
            try {
                var outcome=expiry.expire(candidate);
                meters.counter("marketplace.expiry.scan", "outcome",outcome.name().toLowerCase(java.util.Locale.ROOT)).increment();
                if (outcome==ExpiryService.Outcome.EXPIRED) expired++;
            } catch (RuntimeException | JsonProcessingException exception) {
                // One failed row must not starve the remaining overdue reservations.
                meters.counter("marketplace.expiry.scan", "outcome","error").increment();
                LOG.error("Could not expire trade {}",candidate.tradeId(),exception);
            }
        }
        return expired;
    }
}
