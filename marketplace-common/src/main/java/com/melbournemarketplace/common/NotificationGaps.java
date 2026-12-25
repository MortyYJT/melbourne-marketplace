package com.melbournemarketplace.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface NotificationGaps {
    List<String> TYPES = List.of("OfferSubmitted", "OfferRoundAdded", "OfferEnded", "ReservationCreated",
            "ReservationConfirmed", "ReservationEnded", "CompletionReported", "TradeCompleted", "CompletionClosed",
            "ListingOfflined", "RiskFlagStarted", "RiskFlagEnded");

    record Source(UUID eventId, String eventType, int schemaVersion, UUID aggregateId, String aggregateType,
                  long aggregateVersion, Instant occurredAt, String correlationId, String payload) {
        public byte[] envelope(ObjectMapper json) {
            var original = new OutboxQueue.Claim(eventId, null, 0, eventType, schemaVersion, aggregateId,
                    aggregateType, aggregateVersion, occurredAt, null, correlationId, payload);
            return EventEnvelope.encode(json, original).getBytes(StandardCharsets.UTF_8);
        }
    }

    @Select("SELECT event_id FROM outbox ORDER BY event_id DESC LIMIT 1")
    UUID ceiling();

    // Bound the history examined even if every retained event already has an Inbox record.
    @Select("""
            <script>
            SELECT event_id FROM outbox WHERE event_id &lt;= #{through}
            <if test="after != null"> AND event_id > #{after}</if>
            ORDER BY event_id OFFSET 4095 LIMIT 1
            </script>
            """)
    UUID windowEnd(UUID after, UUID through);

    // A scalar lookup on the unique Inbox key avoids hashing the entire consumer history for every window.
    @Select("""
            <script>
            SELECT o.event_id,o.event_type,o.schema_version,o.aggregate_id,o.aggregate_type,
                   o.aggregate_version,o.occurred_at,o.correlation_id,o.payload::text
            FROM outbox o
            WHERE o.event_id &lt;= #{end}
              <if test="after != null">AND o.event_id > #{after}</if>
              AND o.deliver_at IS NULL AND o.last_error IS DISTINCT FROM 'INVALID_ENVELOPE'
              AND (o.status!='FAILED' OR o.last_error='RETRY_EXHAUSTED')
              AND o.event_type IN
              <foreach collection="types" item="type" open="(" separator="," close=")">#{type}</foreach>
              AND (o.event_type!='ListingOfflined' OR coalesce(o.payload->>'reason','') NOT IN ('SELLER','COMPLETION_TIMEOUT'))
              AND (SELECT 1 FROM inbox i WHERE i.consumer='immediate-v1' AND i.event_id=o.event_id) IS NULL
            ORDER BY o.event_id LIMIT #{limit}
            </script>
            """)
    List<Source> missing(UUID after, UUID end, List<String> types, int limit);
}
