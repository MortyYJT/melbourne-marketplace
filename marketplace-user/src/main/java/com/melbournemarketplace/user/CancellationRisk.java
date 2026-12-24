package com.melbournemarketplace.user;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CancellationRisk {
    @Select("""
            <script>
            SELECT actor_id FROM cancellation_events WHERE actor_id IN
            <foreach collection="buyers" item="buyer" open="(" separator="," close=")">#{buyer}</foreach>
            AND occurred_at > #{start} AND occurred_at &lt;= #{now}
            GROUP BY actor_id HAVING count(*) >= 6
            </script>
            """)
    Set<UUID> flagged(List<UUID> buyers, Instant start, Instant now);
}
