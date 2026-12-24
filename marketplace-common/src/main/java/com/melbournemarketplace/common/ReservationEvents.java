package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ReservationEvents {
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,payload,
                               correlation_id,status,occurred_at,next_attempt_at)
            VALUES(#{event},#{trade},'TRADE',#{version},#{type},
                   jsonb_build_object('tradeId',#{trade},'listingId',#{listing},'status',#{status},'version',#{version}),
                   #{trace},'PENDING',#{now},#{now})
            """)
    void transition(UUID event, UUID trade, UUID listing, long version, String type, String status, String trace, Instant now);

    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,payload,
                               correlation_id,status,occurred_at,deliver_at,next_attempt_at)
            VALUES(#{event},#{trade},'TRADE',1,'ReservationExpiryCheck',
                   jsonb_build_object('tradeId',#{trade},'listingId',#{listing},'expectedVersion',1,
                                      'dueAt',#{due}::timestamptz),
                   #{trace},'PENDING',#{now},#{due},#{due})
            """)
    void check(UUID event, UUID trade, UUID listing, Instant due, String trace, Instant now);

    @Insert("""
            INSERT INTO reminder_jobs(id,subject_type,subject_id,node,generation,status,due_at,valid_until,
                                      next_attempt_at,created_at)
            VALUES(#{id},'TRADE',#{trade},'RESERVATION_LAST_2H',1,'PENDING',#{at},#{due},#{at},#{now})
            """)
    void reminder(UUID id, UUID trade, Instant at, Instant due, Instant now);
}
