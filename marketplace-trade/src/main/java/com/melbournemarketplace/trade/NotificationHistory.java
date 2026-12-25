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

    record End(String status, Instant endedAt) {}

    @Select("""
            SELECT status,ended_at FROM trades WHERE listing_id=#{listing} AND ended_at<=#{at}
            ORDER BY ended_at DESC LIMIT 1
            """)
    End lastEnd(UUID listing, Instant at);

    record Pauses(long generations, long micros) {}

    // Each acceptance advances the clock generation. A direct handoff has no intervening resume.
    @Select("""
            SELECT count(*) + count(*) FILTER (WHERE ended_at IS DISTINCT FROM next_start),
                   coalesce(sum(extract(epoch FROM ended_at-created_at)*1000000),0)::bigint
            FROM (
                SELECT created_at,ended_at,lead(created_at) OVER (ORDER BY created_at,id) AS next_start
                FROM trades WHERE listing_id=#{listing} AND created_at>#{since} AND ended_at<=#{at}
                  AND status IN ('CANCELLED','EXPIRED')
            ) pauses
            """)
    Pauses pauses(UUID listing, Instant since, Instant at);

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

    // The original stage and its participants remain verifiable after a handoff to another trade.
    @Select("""
            SELECT EXISTS (
                SELECT FROM trades t JOIN trade_status_history h ON h.trade_id=t.id AND h.trade_version=#{version}
                WHERE t.id=#{trade} AND t.listing_id=#{listing} AND t.seller_id=#{seller}
                  AND h.occurred_at<=#{due} AND t.version>=h.trade_version
                  AND CASE #{node}
                    WHEN 'RESERVATION_LAST_2H' THEN h.to_status='PENDING_CONFIRMATION'
                        AND t.buyer_id=#{recipient} AND t.reservation_due_at=#{cutoff}
                    WHEN 'RESERVED_DAY_7' THEN h.to_status='RESERVED'
                        AND #{recipient} IN (t.buyer_id,t.seller_id) AND #{cutoff}::timestamptz IS NULL
                    WHEN 'COMPLETION_LAST_24H' THEN h.to_status='PENDING_COMPLETION'
                        AND t.completion_due_at=#{cutoff}
                        AND ((h.actor_id=t.buyer_id AND #{recipient}=t.seller_id)
                          OR (h.actor_id=t.seller_id AND #{recipient}=t.buyer_id))
                  END)
            """)
    boolean reminderRecipient(UUID trade, long version, UUID listing, UUID seller, String node,
                              UUID recipient, Instant due, Instant cutoff);
}
