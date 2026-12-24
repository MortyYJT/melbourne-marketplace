package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReservationEvents {
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,payload,
                               correlation_id,status,occurred_at,next_attempt_at)
            VALUES(#{event},#{trade},'TRADE',#{version},#{type},
                   jsonb_strip_nulls(jsonb_build_object('tradeId',#{trade},'listingId',#{listing},'status',#{status},
                       'version',#{version},'reason',#{reason}::text)),
                   #{trace},'PENDING',#{now},#{now})
            """)
    void transition(UUID event, UUID trade, UUID listing, long version, String type, String status,
                    String reason, String trace, Instant now);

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
            VALUES(#{id},'TRADE',#{trade},#{node},#{generation},'PENDING',#{at},#{due},#{at},#{now})
            """)
    void reminder(UUID id, UUID trade, String node, long generation, Instant at, Instant due, Instant now);

    @Insert("""
            INSERT INTO reminder_jobs(id,subject_type,subject_id,node,generation,status,due_at,next_attempt_at,created_at)
            VALUES(#{id},'TRADE',#{trade},#{node},#{generation},'PENDING',#{at},#{at},#{now})
            """)
    void followUp(UUID id, UUID trade, String node, long generation, Instant at, Instant now);

    @Select("""
            SELECT id FROM reminder_jobs WHERE status IN ('PENDING','PROCESSING','FAILED') AND
                ((subject_type='LISTING' AND subject_id=#{listing} AND node='LISTING_LAST_3D' AND generation<=#{generation})
                 OR (subject_type='TRADE' AND subject_id=#{trade} AND node IN ('RESERVATION_LAST_2H','RESERVED_DAY_3','RESERVED_DAY_7','COMPLETION_LAST_24H')))
            ORDER BY id FOR UPDATE
            """)
    List<UUID> lockJobs(UUID listing, long generation, UUID trade);

    @Update("""
            UPDATE reminder_jobs SET status='SKIPPED',lease_owner=NULL,lease_until=NULL,next_attempt_at=NULL
            WHERE subject_type='TRADE' AND subject_id=#{trade} AND node IN ('RESERVATION_LAST_2H','RESERVED_DAY_3','RESERVED_DAY_7','COMPLETION_LAST_24H')
              AND status IN ('PENDING','PROCESSING','FAILED')
            """)
    void retire(UUID trade);

    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,payload,
                               correlation_id,status,occurred_at,next_attempt_at)
            VALUES(#{event},#{trade},'TRADE',#{version},#{type},
                   jsonb_strip_nulls(jsonb_build_object('tradeId',#{trade},'version',#{version},
                       'actorRole',#{role},'completionDueAt',#{due}::timestamptz)),
                   #{trace},'PENDING',#{now},#{now})
            """)
    void completion(UUID event, UUID trade, long version, String type, String role, Instant due, String trace, Instant now);
}
