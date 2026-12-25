package com.melbournemarketplace.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingCacheGaps {
    String CONSUMER = "listing-cache-v1";
    String TYPES = "('ListingChanged','ListingRenewed','ListingOfflined')";

    record Source(UUID eventId, String eventType, int schemaVersion, UUID aggregateId, String aggregateType,
                  long aggregateVersion, Instant occurredAt, Instant deliverAt, String correlationId,
                  String payload, boolean processed) {
        public void validate(ObjectMapper json) {
            // The publisher checks the same identity, payload fields, read version and delivery kind.
            EventEnvelope.encode(json, new OutboxQueue.Claim(eventId, null, 0, eventType, schemaVersion,
                    aggregateId, aggregateType, aggregateVersion, occurredAt, deliverAt, correlationId, payload));
        }
    }

    @Select("""
            SELECT o.event_id,o.event_type,o.schema_version,o.aggregate_id,o.aggregate_type,o.aggregate_version,
                   o.occurred_at,o.deliver_at,o.correlation_id,o.payload::text,
                   EXISTS (SELECT FROM inbox i WHERE i.consumer=#{consumer} AND i.event_id=o.event_id) AS processed
            FROM outbox o WHERE o.event_id=#{event} AND o.event_type IN
            """ + TYPES)
    Source source(UUID event, String consumer);

    @Select("SELECT event_id FROM outbox ORDER BY event_id DESC LIMIT 1")
    UUID ceiling();

    // Bound even a scan of fully processed history to one primary-key window at a time.
    @Select("""
            <script>
            SELECT event_id FROM outbox WHERE event_id &lt;= #{through}
            <if test="after != null">AND event_id > #{after}</if>
            ORDER BY event_id OFFSET 4095 LIMIT 1
            </script>
            """)
    UUID windowEnd(UUID after, UUID through);

    @Select("""
            <script>
            SELECT o.event_id FROM outbox o WHERE o.event_id &lt;= #{end}
            <if test="after != null">AND o.event_id > #{after}</if>
            AND o.event_type IN
            """ + TYPES + """
            AND (SELECT 1 FROM inbox i WHERE i.consumer=#{consumer} AND i.event_id=o.event_id) IS NULL
            ORDER BY o.event_id LIMIT #{limit}
            </script>
            """)
    List<UUID> missing(UUID after, UUID end, String consumer, int limit);
}
