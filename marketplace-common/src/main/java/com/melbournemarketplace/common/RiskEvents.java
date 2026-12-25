package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface RiskEvents {
    @Insert("""
            INSERT INTO outbox(event_id,aggregate_id,aggregate_type,aggregate_version,event_type,
                               payload,correlation_id,status,occurred_at,next_attempt_at)
            VALUES(#{event},#{owner},'RISK',#{version},#{type},
                   jsonb_build_object('userId',#{owner},'periodId',#{period},'action',#{action}),
                   #{trace},'PENDING',#{at},#{now})
            """)
    void change(UUID event, UUID owner, UUID period, long version, String type, String action,
                String trace, Instant at, Instant now);
}
