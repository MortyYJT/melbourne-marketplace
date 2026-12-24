package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ListingReminders {
    @Select("""
            SELECT id FROM reminder_jobs WHERE subject_type='LISTING' AND subject_id=#{listing}
              AND node='LISTING_LAST_3D' AND generation<=#{generation}
              AND status IN ('PENDING','PROCESSING','FAILED') ORDER BY id FOR UPDATE
            """)
    List<UUID> lockOutstanding(UUID listing, long generation);

    @Update("""
            UPDATE reminder_jobs SET status='SKIPPED', lease_owner=NULL, lease_until=NULL, next_attempt_at=NULL
            WHERE subject_type='LISTING' AND subject_id=#{listing} AND node='LISTING_LAST_3D'
              AND generation<=#{generation} AND status IN ('PENDING','PROCESSING','FAILED')
            """)
    void retireThrough(UUID listing, long generation);

    @Insert("""
            INSERT INTO reminder_jobs(id,subject_type,subject_id,node,generation,status,due_at,valid_until,next_attempt_at)
            VALUES (#{id},'LISTING',#{listing},'LISTING_LAST_3D',#{generation},'PENDING',#{due},#{expires},#{due})
            """)
    void schedule(UUID id, UUID listing, long generation, Instant due, Instant expires);
}
