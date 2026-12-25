package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.CorrelationIdFilter;
import jakarta.validation.Validator;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ExpiryInbox {
    static class RetryLater extends RuntimeException {
        RetryLater(ExpiryService.Outcome outcome) {super("Expiry check must be retried: "+outcome);}
    }
    private final JdbcTemplate jdbc;
    private final ExpiryService expiry;
    private final Validator validator;
    private final MeterRegistry meters;
    ExpiryInbox(JdbcTemplate jdbc,ExpiryService expiry,Validator validator,MeterRegistry meters) {
        this.jdbc=jdbc;this.expiry=expiry;this.validator=validator;this.meters=meters;
    }
    @Transactional(rollbackFor=JsonProcessingException.class)
    public void accept(ExpiryEvent event) throws JsonProcessingException {
        if (!validator.validate(event).isEmpty()) throw new IllegalArgumentException("Invalid expiry event");
        var trigger=new ExpiryService.Trigger(UUID.fromString(event.tradeId()),event.version(),Instant.parse(event.dueAt()));
        if (jdbc.update("INSERT INTO inbox(event_id) VALUES (?) ON CONFLICT DO NOTHING",UUID.fromString(event.eventId()))==0) { record("duplicate",event.eventId().toString()); return; }
        record("processed",event.eventId().toString());
        String previous=MDC.get(CorrelationIdFilter.MDC_KEY);
        MDC.put(CorrelationIdFilter.MDC_KEY,event.correlationId());
        try {
            var outcome=expiry.expire(trigger);
            if (outcome==ExpiryService.Outcome.NOT_DUE || outcome==ExpiryService.Outcome.BUSY)
                throw new RetryLater(outcome);
        } finally {
            if(previous==null) MDC.remove(CorrelationIdFilter.MDC_KEY);
            else MDC.put(CorrelationIdFilter.MDC_KEY,previous);
        }
    }
    private void record(String outcome,String eventId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                meters.counter("marketplace.inbox", "consumer","trade", "outcome",outcome).increment();
                LoggerFactory.getLogger(ExpiryInbox.class).info("Inbox {} eventId={}",outcome,eventId);
            }
        });
    }
}
