package com.melbournemarketplace.user;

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
    // Match the UTC expression in cancellation_actor_expiry, independent of local DST changes.
    String EXPIRY = "((occurred_at AT TIME ZONE 'UTC') + window_us * interval '1 microsecond')";
    String LIVE = " AND #{now} >= occurred_at AND " + EXPIRY + " > (#{now}::timestamptz AT TIME ZONE 'UTC')";

    record Count(long total, Instant nextExpiryAt) {
        public boolean active() { return total >= THRESHOLD; }
    }

    @Select("SELECT count(*) AS total, min(" + EXPIRY + ") AT TIME ZONE 'UTC' AS next_expiry_at "
            + "FROM cancellation_events WHERE actor_id=#{owner}" + LIVE)
    Count countAt(UUID owner, Instant now);

    // Offer pages must include older cancellations whose original windows are still live.
    default Set<UUID> flagged(List<UUID> buyers, Instant now) {
        return flagged(buyers, null, now);
    }

    @Select("""
            <script>
            SELECT actor_id FROM cancellation_events WHERE actor_id IN
            <foreach collection="buyers" item="buyer" open="(" separator="," close=")">#{buyer}</foreach>
            <if test="start != null">AND occurred_at > #{start}</if>
            """ + LIVE + " GROUP BY actor_id HAVING count(*) >= " + THRESHOLD + "</script>")
    Set<UUID> flagged(List<UUID> buyers, Instant start, Instant now);

    @Insert("""
            INSERT INTO cancellation_events(trade_id,actor_id,actor_role,occurred_at,window_us)
            VALUES(#{trade},#{actor},#{role},#{now},#{windowUs})
            """)
    void recordCancellation(UUID trade, UUID actor, String role, Instant now, long windowUs);

    // A new cancellation may arrive before the user lock. Reconcile under that lock.
    @Select("SELECT p.user_id FROM risk_flag_periods p WHERE ended_at IS NULL AND "
            + "(SELECT count(*) FROM cancellation_events WHERE actor_id=p.user_id AND "
            + EXPIRY + " > (statement_timestamp() AT TIME ZONE 'UTC')) < " + THRESHOLD
            + " ORDER BY p.started_at,p.user_id LIMIT 100")
    List<UUID> duePeriods();

    @Select("SELECT id FROM risk_flag_periods WHERE user_id=#{owner} AND ended_at IS NULL FOR UPDATE")
    Optional<UUID> lockPeriod(UUID owner);

    @Select("SELECT " + EXPIRY + " AT TIME ZONE 'UTC' FROM cancellation_events "
            + "WHERE actor_id=#{owner} AND occurred_at<=#{now} ORDER BY " + EXPIRY
            + " DESC LIMIT 1 OFFSET " + (THRESHOLD - 1))
    Instant sixthLatestExpiry(UUID owner, Instant now);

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
