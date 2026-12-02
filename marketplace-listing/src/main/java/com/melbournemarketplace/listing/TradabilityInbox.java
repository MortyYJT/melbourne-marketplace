package com.melbournemarketplace.listing;

import jakarta.validation.Validator;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class TradabilityInbox {
    private final JdbcTemplate jdbc;
    private final PublicationMapper projection;
    private final ListingDetailCache cache;
    private final Validator validator;
    private final MeterRegistry meters;
    TradabilityInbox(JdbcTemplate jdbc,PublicationMapper projection,ListingDetailCache cache,Validator validator,MeterRegistry meters) {
        this.jdbc=jdbc;this.projection=projection;this.cache=cache;this.validator=validator;this.meters=meters;
    }
    @Transactional
    public void accept(TradabilityEvent event) {
        if (!validator.validate(event).isEmpty() || event.status().equals("RESERVED")!=(event.activeTradeId()!=null))
            throw new IllegalArgumentException("Invalid tradability event");
        if(jdbc.update("INSERT INTO inbox(event_id) VALUES (?) ON CONFLICT DO NOTHING",event.eventId())==0) { record("duplicate",event.eventId().toString()); return; }
        record("processed",event.eventId().toString());
        var sellers=jdbc.queryForList("SELECT seller_id FROM listings WHERE id=?",java.util.UUID.class,event.listingId());
        if(sellers.isEmpty() || !sellers.getFirst().equals(event.sellerId()))
            throw new IllegalArgumentException("Unknown listing or mismatched seller");
        var snapshot=new TradeApi.Snapshot(event.listingId(),event.sellerId(),event.status(),event.activeTradeId(),event.version(),event.occurredAt());
        if(projection.project(snapshot)>0) cache.evictAfterCommit(event.listingId(), jdbc.queryForObject("SELECT read_version FROM listings WHERE id=?", Long.class, event.listingId()));
    }
    private void record(String outcome,String eventId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                meters.counter("marketplace.inbox", "consumer","listing", "outcome",outcome).increment();
                LoggerFactory.getLogger(TradabilityInbox.class).info("Inbox {} eventId={}",outcome,eventId);
            }
        });
    }
}
