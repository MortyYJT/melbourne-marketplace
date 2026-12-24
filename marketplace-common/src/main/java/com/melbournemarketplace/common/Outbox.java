package com.melbournemarketplace.common;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface Outbox {
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,next_attempt_at)
            VALUES (#{event},#{listing},'LISTING',#{readVersion},#{type},
                    jsonb_build_object('listingId',#{listing},'contentVersion',#{contentVersion},
                        'readVersion',#{readVersion},'expiryGeneration',#{generation},'reason',#{reason}),
                    #{correlationId},'PENDING',clock_timestamp())
            """)
    void listingEvent(UUID event, UUID listing, long contentVersion, long readVersion, long generation,
                      String type, String reason, String correlationId);

    // Derive the timed envelope from the same persisted node, generation and deadline as the scan job.
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,deliver_at,next_attempt_at)
            SELECT #{event},subject_id,subject_type,#{readVersion},'ReminderDue',
                   jsonb_build_object('subjectId',subject_id,'subjectType',subject_type,'node',node,
                       'generation',generation,'dueAt',due_at,'validUntil',valid_until),
                   #{correlationId},'PENDING',due_at,due_at
            FROM reminder_jobs WHERE id=#{job}
            """)
    int reminderDue(UUID event, UUID job, long readVersion, String correlationId);
}
