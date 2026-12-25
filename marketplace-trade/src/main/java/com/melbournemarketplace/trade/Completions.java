package com.melbournemarketplace.trade;

import com.melbournemarketplace.trade.Reservations.Active;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface Completions {
    // The accepted offer and both waiting states must share one lock order.
    @Select("""
            SELECT id,buyer_id,seller_id,listing_version_no,status,version,current_round,expires_at
            FROM offers WHERE listing_id=#{listing} AND
              (status IN ('PENDING_SELLER','PENDING_BUYER')
                OR id=(SELECT offer_id FROM trades WHERE listing_id=#{listing} AND id=#{trade}))
            ORDER BY id FOR UPDATE
            """)
    List<OfferNegotiations.State> lockOffers(UUID listing, UUID trade);

    @Update("""
            UPDATE trades SET status='PENDING_COMPLETION',version=version+1,updated_at=#{now},
                buyer_confirmed_at=CASE WHEN buyer_id=#{actor} THEN #{now}::timestamptz END,
                seller_confirmed_at=CASE WHEN seller_id=#{actor} THEN #{now}::timestamptz END,completion_due_at=#{due}
            WHERE id=#{trade.id} AND version=#{trade.version} AND status='RESERVED'
            """)
    int report(Active trade, UUID actor, Instant now, Instant due);

    @Update("""
            UPDATE trades SET status='COMPLETED',version=version+1,updated_at=#{now},end_actor_id=#{actor},
                buyer_confirmed_at=coalesce(buyer_confirmed_at,#{now}),
                seller_confirmed_at=coalesce(seller_confirmed_at,#{now}),
                completed_at=#{now},ended_at=#{now},contact_until=#{until}
            WHERE id=#{trade.id} AND version=#{trade.version} AND status='PENDING_COMPLETION'
              AND completion_due_at=#{trade.completionDueAt} AND completion_due_at>#{now}
              AND ((buyer_id=#{actor} AND buyer_confirmed_at IS NULL)
                OR (seller_id=#{actor} AND seller_confirmed_at IS NULL))
            """)
    int complete(Active trade, UUID actor, Instant now, Instant until);

    @Update("""
            UPDATE trades SET status='CLOSED',version=version+1,updated_at=#{now},ended_at=#{now},
                end_reason='COMPLETION_TIMEOUT'
            WHERE id=#{trade.id} AND version=#{trade.version} AND status='PENDING_COMPLETION'
              AND completion_due_at=#{trade.completionDueAt} AND completion_due_at<=#{now}
            """)
    int close(Active trade, Instant now);

    @Insert("""
            INSERT INTO trade_status_history(trade_id,trade_version,from_status,to_status,action,actor_type,
                                             actor_id,trigger_source,reason,correlation_id,occurred_at)
            VALUES (#{trade.id},#{trade.version}+1,#{trade.status},#{status},#{action},#{role},
                    #{actor},#{source},#{reason},#{trace},#{now})
            """)
    void history(Active trade, String status, String action, String role, UUID actor, String source, String reason,
                 String trace, Instant now);
}
