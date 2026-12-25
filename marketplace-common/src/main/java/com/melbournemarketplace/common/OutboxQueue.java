package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface OutboxQueue {
    record Claim(UUID eventId, UUID leaseOwner, int attempts, String eventType, int schemaVersion,
                 UUID aggregateId, String aggregateType, long aggregateVersion, Instant occurredAt,
                 Instant deliverAt, String correlationId, String payload) {}

    @Select("SELECT clock_timestamp()")
    Instant now();

    // Each scan uses the matching partial index. A missing retry time means immediately eligible.
    @Select("""
            SELECT event_id FROM outbox
            WHERE status='SENDING' AND lease_until<=#{now} AND (deliver_at IS NULL OR deliver_at<=#{now})
            ORDER BY lease_until,event_id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<UUID> expired(Instant now, int limit);

    @Select("""
            SELECT event_id FROM outbox
            WHERE status='PENDING' AND next_attempt_at<=#{now} AND (deliver_at IS NULL OR deliver_at<=#{now})
            ORDER BY next_attempt_at,event_id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<UUID> due(Instant now, int limit);

    @Select("""
            SELECT event_id FROM outbox
            WHERE status='PENDING' AND next_attempt_at IS NULL AND (deliver_at IS NULL OR deliver_at<=#{now})
            ORDER BY next_attempt_at,event_id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<UUID> immediate(Instant now, int limit);

    String RESERVATION_TIMER = """
            (event_type='ReservationExpiryCheck'
             OR (event_type='ReminderDue' AND payload->>'node'='RESERVATION_LAST_2H'))
            """;

    // Writers initially set next_attempt_at to the deadline. After an attempt it gates retries.
    // Expose the same upper bound on the pending index so future arrivals stay out of this scan.
    @Select("""
            SELECT event_id FROM outbox
            WHERE deliver_at>#{now} AND deliver_at<=#{through}
              AND ((status='SENDING' AND lease_until<=#{now})
                OR (status='PENDING' AND next_attempt_at IS NULL)
                OR (status='PENDING' AND next_attempt_at<=#{through}
                    AND (next_attempt_at<=#{now} OR (attempts=0 AND next_attempt_at=deliver_at))))
              AND
            """ + RESERVATION_TIMER + """
            ORDER BY deliver_at,event_id LIMIT #{limit} FOR UPDATE SKIP LOCKED
            """)
    List<UUID> timers(Instant now, Instant through, int limit);

    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select(value = """
            <script>
            UPDATE outbox SET status='SENDING',lease_owner=gen_random_uuid(),
                   lease_until=clock_timestamp()+#{seconds}*interval '1 second',next_attempt_at=NULL
            WHERE event_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            RETURNING event_id,lease_owner,attempts,event_type,schema_version,aggregate_id,aggregate_type,
                      aggregate_version,occurred_at,deliver_at,correlation_id,payload::text
            </script>
            """, affectData = true)
    List<Claim> claim(List<UUID> ids, int seconds);

    // Take the lock before reading the clock. A writer might hold this row across lease expiry.
    String OWNED = """
            WITH owned AS MATERIALIZED (
                SELECT event_id FROM outbox
                WHERE event_id=#{claim.eventId} AND status='SENDING' AND lease_owner=#{claim.leaseOwner}
                FOR UPDATE
            ), checked AS MATERIALIZED (
                SELECT event_id,clock_timestamp() AS checked_at FROM owned
            )
            """;
    String LIVE = """
            FROM checked c WHERE o.event_id=c.event_id AND o.lease_until>c.checked_at
            """;

    // Charge the attempt before transport so a lost reply also counts against the retry budget.
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select(value = OWNED + """
            UPDATE outbox o SET attempts=attempts+1
            """ + LIVE + """
            AND (o.deliver_at IS NULL OR o.deliver_at<=c.checked_at
                 OR (o.deliver_at<=c.checked_at+#{lookaheadSeconds}*interval '1 second' AND
            """ + RESERVATION_TIMER + ")) RETURNING c.checked_at", affectData = true)
    Instant beginAttempt(Claim claim, int lookaheadSeconds);

    @Update(OWNED + """
            UPDATE outbox o SET status=#{status},lease_owner=NULL,lease_until=NULL,last_error=#{error},
                   sent_at=CASE WHEN #{status}='SENT' THEN c.checked_at END,
                   next_attempt_at=CASE WHEN #{status}='PENDING'
                       THEN c.checked_at + (#{delayMillis} * interval '1 millisecond') END
            """ + LIVE)
    int finish(Claim claim, String status, String error, int delayMillis);

    @Update("""
            UPDATE outbox SET status='PENDING',attempts=0,last_error=NULL,
                   next_attempt_at=greatest(clock_timestamp(),deliver_at)
            WHERE event_id=#{event} AND status='FAILED' AND last_error='RETRY_EXHAUSTED' AND attempts=#{limit}
            """)
    int replay(UUID event, int limit);
}
