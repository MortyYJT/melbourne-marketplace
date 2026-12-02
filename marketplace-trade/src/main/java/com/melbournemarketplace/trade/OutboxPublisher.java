package com.melbournemarketplace.trade;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final OutboxSender sender;

    OutboxPublisher(JdbcTemplate jdbc, PlatformTransactionManager manager, OutboxSender sender) {
        this.jdbc=jdbc;
        this.transaction=new TransactionTemplate(manager);
        this.sender=sender;
    }

    @Scheduled(fixedDelayString="${marketplace.mq.poll-ms:1000}")
    void poll() {
        String owner=UUID.randomUUID().toString();
        // The lease is longer than a batch of ten bounded (three-second) sends.
        var events=transaction.execute(status -> jdbc.query("""
                WITH candidates AS (
                    SELECT event_id FROM outbox
                    WHERE (status='PENDING' AND next_attempt_at<=clock_timestamp())
                       OR (status='SENDING' AND lease_until<clock_timestamp())
                    ORDER BY next_attempt_at,event_id LIMIT 10 FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox o SET status='SENDING',lease_owner=?,
                    lease_until=clock_timestamp()+interval '60 seconds',attempts=attempts+1
                FROM candidates c WHERE o.event_id=c.event_id
                RETURNING o.event_id,o.event_type,o.payload::text,o.attempts,o.trace_context::text,o.correlation_id
                """, (row,n) -> new OutboxEvent(row.getObject(1,UUID.class),row.getString(2),row.getString(3),row.getInt(4),row.getString(5),row.getString(6)),owner));
        for (var event:events) {
            try { sender.send(event); }
            catch (Exception exception) {
                boolean failed=event.attempts()>=10;
                long delay=ThreadLocalRandom.current().nextLong(1000,2001)*(1L<<Math.min(event.attempts()-1,8));
                jdbc.update("""
                        UPDATE outbox SET status=?,next_attempt_at=clock_timestamp()+(? * interval '1 millisecond'),
                            lease_owner=NULL,lease_until=NULL WHERE event_id=? AND lease_owner=?
                        """,failed?"FAILED":"PENDING",delay,event.eventId(),owner);
                log.error("Outbox send failed eventId={} attempts={} terminal={}",event.eventId(),event.attempts(),failed,exception);
                continue;
            }
            // A crash/unknown database outcome leaves a lease to reclaim; resend is safe by eventId.
            jdbc.update("UPDATE outbox SET status='SENT',lease_owner=NULL,lease_until=NULL WHERE event_id=? AND lease_owner=?",
                    event.eventId(),owner);
        }
    }
}
