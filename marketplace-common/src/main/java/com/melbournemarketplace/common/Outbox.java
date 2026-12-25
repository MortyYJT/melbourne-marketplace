package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface Outbox {
    default void listingEvent(UUID event, UUID listing, long contentVersion, long readVersion, long generation,
                              String type, String reason, String correlationId) {
        listingEventAt(event, listing, contentVersion, readVersion, generation, type, reason, correlationId, null);
    }

    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,occurred_at,next_attempt_at)
            VALUES (#{event},#{listing},'LISTING',#{readVersion},#{type},
                    jsonb_build_object('listingId',#{listing},'contentVersion',#{contentVersion},
                        'readVersion',#{readVersion},'expiryGeneration',#{generation},'reason',#{reason}),
                    #{correlationId},'PENDING',coalesce(#{now},clock_timestamp()),coalesce(#{now},clock_timestamp()))
            """)
    void listingEventAt(UUID event, UUID listing, long contentVersion, long readVersion, long generation,
                        String type, String reason, String correlationId, Instant now);

    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,occurred_at,next_attempt_at)
            VALUES (#{event},#{offer},'OFFER',1,'OfferSubmitted',
                    jsonb_build_object('offerId',#{offer},'round',1,'action','SUBMIT','recipientId',#{seller}),
                    #{correlationId},'PENDING',#{now},#{now})
            """)
    void offerSubmitted(UUID event, UUID offer, UUID seller, String correlationId, Instant now);

    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,occurred_at,next_attempt_at)
            VALUES (#{event},#{offer},'OFFER',#{version},'OfferRoundAdded',
                    jsonb_build_object('offerId',#{offer},'round',#{round},'action',#{action},'recipientId',#{recipient}),
                    #{correlationId},'PENDING',#{now},#{now})
            """)
    void offerRoundAdded(UUID event, UUID offer, long version, int round, String action, UUID recipient,
                         String correlationId, Instant now);

    default void offerExpired(UUID offer, long version, int round, UUID buyer, UUID seller,
                              String correlationId, Instant now) {
        for (var recipient : java.util.List.of(buyer, seller)) {
            offerEnded(Ids.newId(), offer, version, round, "EXPIRED", recipient, "OFFER_EXPIRED", correlationId, now);
        }
    }

    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,occurred_at,next_attempt_at)
            VALUES (#{event},#{offer},'OFFER',#{version},'OfferEnded',
                    jsonb_build_object('offerId',#{offer},'round',#{round},'action',#{action},
                        'recipientId',#{recipient},'reason',#{reason}),
                    #{correlationId},'PENDING',#{now},#{now})
            """)
    void offerEnded(UUID event, UUID offer, long version, int round, String action, UUID recipient,
                    String reason, String correlationId, Instant now);

    default int reminderDue(UUID event, UUID job, long readVersion, String correlationId) {
        return reminderDueAt(event, job, readVersion, correlationId, null);
    }

    // Derive the timed envelope from the same persisted node, generation and deadline as the scan job.
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,occurred_at,deliver_at,next_attempt_at)
            SELECT #{event},subject_id,subject_type,#{readVersion},'ReminderDue',
                   jsonb_strip_nulls(jsonb_build_object('subjectId',subject_id,'subjectType',subject_type,'node',node,
                       'generation',generation,'dueAt',due_at,'validUntil',valid_until)),
                   #{correlationId},'PENDING',coalesce(#{now},clock_timestamp()),due_at,due_at
            FROM reminder_jobs WHERE id=#{job}
            """)
    int reminderDueAt(UUID event, UUID job, long readVersion, String correlationId, Instant now);
}
