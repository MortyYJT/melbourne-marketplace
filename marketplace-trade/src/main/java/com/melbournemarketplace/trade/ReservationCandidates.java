package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReservationCandidates {
    record Candidate(UUID id, UUID listingId, long version, Instant reservationDueAt) {}

    // Discovery is deliberately unlocked. The shared transition always locks the listing first.
    @Select("""
            <script>
            SELECT id, listing_id, version, reservation_due_at
            FROM trades
            WHERE status='PENDING_CONFIRMATION' AND reservation_due_at &lt;= #{cutoff}
            <if test="after != null">
                AND (reservation_due_at, id) > (#{after.reservationDueAt}, #{after.id})
            </if>
            ORDER BY reservation_due_at, id
            LIMIT #{limit}
            </script>
            """)
    List<Candidate> page(Instant cutoff, Candidate after, int limit);

    @Update("SET LOCAL lock_timeout = '25ms'")
    void limitLockWait();
}
