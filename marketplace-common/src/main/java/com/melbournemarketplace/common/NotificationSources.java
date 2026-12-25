package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface NotificationSources {
    // In particular, both participants of an expired offer are valid, but have different source IDs.
    // After retention, the original envelope and domain history remain sufficient for delivery.
    @Select("""
            SELECT NOT EXISTS (SELECT FROM outbox WHERE event_id=#{fact.eventId}
                AND (last_error='INVALID_ENVELOPE' OR deliver_at IS NOT NULL OR
                     (event_type,aggregate_type,aggregate_id,aggregate_version,occurred_at,payload,schema_version)
                IS DISTINCT FROM (#{fact.eventType},#{fact.aggregateType},#{fact.aggregateId},
                                  #{fact.aggregateVersion},#{fact.occurredAt},#{payload}::jsonb,1)))
            """)
    boolean consistent(EventEnvelope.Fact fact, String payload);

    record Clock(long generation, Instant createdAt, Instant expiresAt) {}

    @Select("""
            SELECT generation,created_at,valid_until FROM reminder_jobs
            WHERE subject_type='LISTING' AND subject_id=#{listing} AND node='LISTING_LAST_3D'
              AND created_at<=#{at} ORDER BY generation DESC LIMIT 1
            """)
    Clock listingClock(UUID listing, Instant at);
}
