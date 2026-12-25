package com.melbournemarketplace.user;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RiskHistory {
    @Select("""
            SELECT EXISTS (
                SELECT FROM risk_flag_periods p WHERE p.id=#{period} AND p.user_id=#{owner}
                  AND (CASE WHEN #{started} THEN p.started_at ELSE p.ended_at END)=#{at}
                  AND (SELECT count(*) FROM risk_flag_periods earlier
                       WHERE earlier.user_id=p.user_id AND earlier.started_at<=p.started_at)*2
                      =#{version}::numeric + CASE WHEN #{started} THEN 1 ELSE 0 END)
            """)
    boolean matches(UUID owner, UUID period, boolean started, long version, Instant at);
}
