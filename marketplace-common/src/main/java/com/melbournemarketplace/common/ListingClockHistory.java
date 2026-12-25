package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingClockHistory {
    // A resumed listing already inside its reminder window can legitimately have no job.
    @Select("""
            SELECT NOT EXISTS (
                SELECT FROM reminder_jobs WHERE subject_type='LISTING' AND subject_id=#{listing}
                  AND node='LISTING_LAST_3D' AND
                    ((generation=#{generation} AND (valid_until>#{at} OR created_at>#{at}))
                     OR (generation>#{generation} AND created_at<#{at})))
            """)
    boolean consistentWithExpiry(UUID listing, long generation, Instant at);
}
