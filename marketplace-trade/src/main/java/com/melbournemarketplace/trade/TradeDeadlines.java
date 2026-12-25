package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface TradeDeadlines {
    record Offer(UUID id, int currentRound, Instant expiresAt) {}
    record Completion(UUID id, UUID listingId, long version, Instant completionDueAt) {}

    // A frozen offer keeps its original deadline, even while another buyer holds the listing.
    @Select("""
            <script>
            SELECT id, current_round, expires_at FROM offers
            WHERE status IN ('PENDING_SELLER','PENDING_BUYER') AND expires_at &lt;= #{cutoff}
            <if test="after != null">
                AND (expires_at, id) > (#{after.expiresAt}, #{after.id})
            </if>
            ORDER BY expires_at, id LIMIT #{limit}
            </script>
            """)
    List<Offer> offers(Instant cutoff, Offer after, int limit);

    @Select("""
            <script>
            SELECT id, listing_id, version, completion_due_at FROM trades
            WHERE status='PENDING_COMPLETION' AND completion_due_at &lt;= #{cutoff}
            <if test="after != null">
                AND (completion_due_at, id) > (#{after.completionDueAt}, #{after.id})
            </if>
            ORDER BY completion_due_at, id LIMIT #{limit}
            </script>
            """)
    List<Completion> completions(Instant cutoff, Completion after, int limit);

    @Update("SET LOCAL lock_timeout = '25ms'")
    void limitLockWait();
}
