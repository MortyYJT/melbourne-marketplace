package com.melbournemarketplace.trade;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ContactCommitments {
    record Stage(String status, long version, Instant reservationDueAt, Instant completionDueAt, Instant completedAt) {
        public boolean visible(Instant now, Duration window) {
            return switch (status) {
                case "RESERVED" -> true;
                case "PENDING_COMPLETION" -> now.isBefore(completionDueAt);
                case "COMPLETED" -> !now.isBefore(completedAt) && now.isBefore(completedAt.plus(window));
                default -> false;
            };
        }

        public boolean elapsed(Instant now) {
            return switch (status) {
                case "PENDING_CONFIRMATION" -> !now.isBefore(reservationDueAt);
                case "PENDING_COMPLETION" -> !now.isBefore(completionDueAt);
                default -> false;
            };
        }
    }

    // The listing is held for share. The trade lock protects the lifecycle and the owner lock protects grants.
    @Select("""
            SELECT t.status,t.version,t.reservation_due_at,t.completion_due_at,t.completed_at
            FROM trades t JOIN offers o ON o.id=t.offer_id
            WHERE t.id=#{trade} AND t.listing_id=#{parties.listingId} AND t.listing_version_no=#{content}
              AND t.buyer_id=#{parties.buyerId} AND t.seller_id=#{parties.sellerId}
              AND o.status='ACCEPTED' AND o.current_round=t.accepted_round
            FOR SHARE OF t
            """)
    Optional<Stage> lock(UUID trade, OfferNegotiations.Parties parties, long content);

    @Delete("""
            DELETE FROM trade_contact_grants WHERE trade_id=#{trade} AND owner_id=#{owner}
              AND channel <> ALL(#{keep,typeHandler=org.apache.ibatis.type.ArrayTypeHandler})
            """)
    void revokeOthers(UUID trade, UUID owner, String[] keep);

    // The caller already holds the owner lock. Use one decision time for all outstanding commitments.
    @Select("""
            WITH decision AS MATERIALIZED (SELECT clock_timestamp() AS checked_at)
            SELECT EXISTS (
                SELECT FROM trades t CROSS JOIN decision d
                WHERE (t.buyer_id=#{owner} OR t.seller_id=#{owner})
                  AND (
                      (t.status='PENDING_CONFIRMATION' AND t.seller_id=#{owner}
                          AND d.checked_at < t.reservation_due_at)
                      OR t.status='RESERVED'
                      OR (t.status='PENDING_COMPLETION' AND d.checked_at < t.completion_due_at)
                  )
                  AND NOT EXISTS (
                      SELECT FROM trade_contact_grants g
                      WHERE g.trade_id=t.id AND g.owner_id=#{owner}
                        AND g.channel=ANY(#{remaining,typeHandler=org.apache.ibatis.type.ArrayTypeHandler})
                  )
            )
            """)
    boolean hasUncoveredTrade(UUID owner, String[] remaining);
}
