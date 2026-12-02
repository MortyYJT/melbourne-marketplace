package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.melbournemarketplace.common.CorrelationIdFilter;
import jakarta.validation.Validator;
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
    ExpiryInbox(JdbcTemplate jdbc,ExpiryService expiry,Validator validator) {
        this.jdbc=jdbc;this.expiry=expiry;this.validator=validator;
    }
    @Transactional(rollbackFor=JsonProcessingException.class)
    public void accept(ExpiryEvent event) throws JsonProcessingException {
        if (!validator.validate(event).isEmpty()) throw new IllegalArgumentException("Invalid expiry event");
        var trigger=new ExpiryService.Trigger(UUID.fromString(event.tradeId()),event.version(),Instant.parse(event.dueAt()));
        if (jdbc.update("INSERT INTO inbox(event_id) VALUES (?) ON CONFLICT DO NOTHING",UUID.fromString(event.eventId()))==0) return;
        try (var correlation=MDC.putCloseable(CorrelationIdFilter.MDC_KEY,event.correlationId())) {
            var outcome=expiry.expire(trigger);
            if (outcome==ExpiryService.Outcome.NOT_DUE || outcome==ExpiryService.Outcome.BUSY)
                throw new RetryLater(outcome);
        }
    }
}
