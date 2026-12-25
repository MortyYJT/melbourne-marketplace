package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface NotificationHistory {
    record Offer(UUID listing, UUID buyer, UUID seller, UUID actor, String action, Instant occurredAt,
                 int currentRound, long version, String status, Instant updatedAt, Instant expiresAt) {}

    @Select("""
            SELECT o.listing_id,o.buyer_id,o.seller_id,r.actor_id,r.action,r.occurred_at,
                   o.current_round,o.version,o.status,o.updated_at,o.expires_at
            FROM offers o JOIN offer_rounds r ON r.offer_id=o.id
            WHERE o.id=#{id} AND r.round_no=#{round} AND r.round_no<=o.current_round
              AND r.actor_id IN (o.buyer_id,o.seller_id)
            """)
    Offer offer(UUID id, long round);

    // Only the selected trade ends at the same instant as a sale or completion timeout closes other offers.
    @Select("""
            SELECT status FROM trades WHERE listing_id=#{listing} AND ended_at=#{at}
              AND status IN ('COMPLETED','CLOSED')
            """)
    String closingTrade(UUID listing, Instant at);

    record Transition(UUID listing, UUID buyer, UUID seller, String action, String role, String status,
                      String fromStatus, String endReason, Instant completionDueAt) {}

    // Cancellation history may contain a private explanation. Only read the terminal code from trades.
    @Select("""
            SELECT t.listing_id,t.buyer_id,t.seller_id,h.action,h.actor_type,h.to_status,
                   h.from_status,t.end_reason,t.completion_due_at
            FROM trades t JOIN trade_status_history h ON h.trade_id=t.id
            WHERE t.id=#{id} AND h.trade_version=#{version} AND h.occurred_at=#{at}
              AND h.trade_version<=t.version
              AND CASE h.actor_type WHEN 'BUYER' THEN h.actor_id=t.buyer_id
                      WHEN 'SELLER' THEN h.actor_id=t.seller_id ELSE h.actor_id IS NULL END
              AND (h.to_status NOT IN ('CANCELLED','COMPLETED','EXPIRED','CLOSED')
                   OR (t.status=h.to_status AND t.ended_at=h.occurred_at
                       AND t.end_actor_id IS NOT DISTINCT FROM h.actor_id))
            """)
    Transition transition(UUID id, long version, Instant at);
}
