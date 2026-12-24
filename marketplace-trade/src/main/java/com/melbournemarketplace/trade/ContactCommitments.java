package com.melbournemarketplace.trade;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ContactCommitments {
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
