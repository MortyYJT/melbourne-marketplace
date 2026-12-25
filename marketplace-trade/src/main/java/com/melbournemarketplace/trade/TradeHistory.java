package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TradeHistory {
    record Position(Instant createdAt, UUID id) {}
    record Reference(UUID id, UUID listingId, Instant createdAt) {}
    record Step(UUID tradeId, String status, Instant at) {}
    record Grant(UUID tradeId, String channel) {}
    record Trade(UUID id, UUID listingId, long listingVersionNo, UUID offerId, int acceptedRound, long amountCents,
                 UUID buyerId, UUID sellerId, String status, long version, Instant reservationDueAt, Instant reservedAt,
                 Instant completionDueAt, Instant buyerConfirmedAt, Instant sellerConfirmedAt,
                 Instant completedAt, Instant endedAt, String endReason) {
        public boolean active(UUID occupiedBy, long currentVersion, Instant now) {
            if (!id.equals(occupiedBy) || listingVersionNo != currentVersion) return false;
            return switch (status) {
                case "PENDING_CONFIRMATION" -> now.isBefore(reservationDueAt);
                case "RESERVED" -> true;
                case "PENDING_COMPLETION" -> now.isBefore(completionDueAt);
                default -> false;
            };
        }
    }

    @Select("""
            SELECT id,listing_id,created_at FROM trades
            WHERE id=#{id} AND (buyer_id=#{viewer} OR seller_id=#{viewer})
            """)
    Optional<Reference> locate(UUID viewer, UUID id);

    String BOUNDARY = """
            <if test="after != null"> AND (created_at,id) &lt; (#{after.createdAt},#{after.id})</if>
            ORDER BY created_at DESC,id DESC LIMIT #{fetch}
            """;

    // The roles are disjoint. Bound each index scan before merging the two streams.
    @Select("""
            <script>
            (SELECT id,listing_id,created_at FROM trades WHERE buyer_id=#{viewer}
            """ + BOUNDARY + """
            ) UNION ALL (
            SELECT id,listing_id,created_at FROM trades WHERE seller_id=#{viewer}
            """ + BOUNDARY + """
            ) ORDER BY created_at DESC,id DESC LIMIT #{fetch}
            </script>
            """)
    List<Reference> page(UUID viewer, Position after, int fetch);

    String IDS = """
            <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            """;

    @Select("""
            <script>
            SELECT o.id FROM offers o JOIN trades t ON t.offer_id=o.id
            WHERE t.id IN
            """ + IDS + " ORDER BY o.id FOR SHARE OF o</script>")
    List<UUID> lockOffers(List<UUID> ids);

    // The composite offer FK fixes both parties and the exact listing version.
    @Select("""
            <script>
            SELECT t.id,t.listing_id,t.listing_version_no,t.offer_id,t.accepted_round,t.amount_cents,
                   t.buyer_id,t.seller_id,t.status,t.version,t.reservation_due_at,t.reserved_at,
                   t.completion_due_at,t.buyer_confirmed_at,t.seller_confirmed_at,
                   t.completed_at,t.ended_at,t.end_reason
            FROM trades t JOIN offers o ON o.id=t.offer_id AND o.status='ACCEPTED' AND o.current_round=t.accepted_round
            JOIN offer_rounds r ON r.offer_id=o.id AND r.round_no=t.accepted_round
                AND r.amount_cents=t.amount_cents AND r.actor_id=t.buyer_id
            WHERE (t.buyer_id=#{viewer} OR t.seller_id=#{viewer}) AND t.id IN
            """ + IDS + " ORDER BY t.id FOR SHARE OF t</script>")
    List<Trade> lock(UUID viewer, List<UUID> ids);

    @Select("""
            <script>
            SELECT trade_id,to_status AS status,occurred_at AS at FROM trade_status_history WHERE trade_id IN
            """ + IDS + " ORDER BY trade_id,trade_version</script>")
    List<Step> steps(List<UUID> ids);

    @Select("""
            <script>
            SELECT trade_id,channel FROM trade_contact_grants WHERE owner_id=#{viewer} AND trade_id IN
            """ + IDS + " ORDER BY trade_id,channel</script>")
    List<Grant> selected(UUID viewer, List<UUID> ids);
}
