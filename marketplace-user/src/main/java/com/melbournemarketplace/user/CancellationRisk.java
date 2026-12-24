package com.melbournemarketplace.user;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CancellationRisk {
    int THRESHOLD = 6;
    Duration WINDOW = Duration.ofDays(30);

    record Count(long total, Instant oldest) {
        public boolean active() { return total >= THRESHOLD; }
        public Instant nextExpiryAt() { return oldest == null ? null : oldest.plus(WINDOW); }
    }

    @Select("""
            SELECT count(*) AS total,min(occurred_at) AS oldest FROM cancellation_events
            WHERE actor_id=#{owner} AND occurred_at>#{start} AND occurred_at<=#{now}
            """)
    Count count(UUID owner, Instant start, Instant now);

    default Count countAt(UUID owner, Instant now) {
        return count(owner, now.minus(WINDOW), now);
    }

    @Select("""
            <script>
            SELECT actor_id FROM cancellation_events WHERE actor_id IN
            <foreach collection="buyers" item="buyer" open="(" separator="," close=")">#{buyer}</foreach>
            AND occurred_at > #{start} AND occurred_at &lt;= #{now}
            GROUP BY actor_id HAVING count(*) >=
            """ + THRESHOLD + "</script>")
    Set<UUID> flagged(List<UUID> buyers, Instant start, Instant now);

    @Insert("""
            INSERT INTO cancellation_events(trade_id,actor_id,actor_role,occurred_at)
            VALUES(#{trade},#{actor},#{role},#{now})
            """)
    void recordCancellation(UUID trade, UUID actor, String role, Instant now);

    @Select("SELECT id FROM risk_flag_periods WHERE user_id=#{owner} AND ended_at IS NULL FOR UPDATE")
    Optional<UUID> lockPeriod(UUID owner);

    @Select("""
            SELECT occurred_at FROM cancellation_events WHERE actor_id=#{owner} AND occurred_at<=#{now}
            ORDER BY occurred_at DESC LIMIT 1 OFFSET
            """ + (THRESHOLD - 1))
    Instant sixthLatest(UUID owner, Instant now);

    @Insert("""
            INSERT INTO risk_flag_periods(id,user_id,started_at,trigger_count,threshold)
            VALUES(#{id},#{owner},#{now},#{total},#{threshold})
            """)
    void start(UUID id, UUID owner, Instant now, long total, int threshold);

    @Update("UPDATE risk_flag_periods SET ended_at=#{at} WHERE id=#{id} AND ended_at IS NULL")
    int close(UUID id, Instant at);

    @Select("SELECT count(*) FROM risk_flag_periods WHERE user_id=#{owner}")
    long periodCount(UUID owner);
}
