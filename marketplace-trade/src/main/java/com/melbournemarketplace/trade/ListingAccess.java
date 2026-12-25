package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingAccess {
    record Evidence(UUID buyerId, String status, Instant deadline, Instant completedAt, Instant waitingUntil) {
        public boolean permits(UUID viewer, Instant now) {
            if (status.equals("COMPLETED")) return buyerId.equals(viewer) && !completedAt.isAfter(now);
            if (deadline != null && !now.isBefore(deadline)) return false;
            return buyerId.equals(viewer) || (waitingUntil != null && now.isBefore(waitingUntil));
        }
    }

    // The caller holds the listing. Lock both possible sources of access before locking the trade.
    @Select("""
            SELECT id FROM offers WHERE listing_id=#{listing} AND listing_version_no=#{version}
              AND ((buyer_id=#{viewer} AND status IN ('PENDING_SELLER','PENDING_BUYER'))
                   OR id IN (SELECT offer_id FROM trades WHERE listing_id=#{listing}
                       AND (id=#{active} OR (CAST(#{active} AS uuid) IS NULL AND status='COMPLETED'))))
            ORDER BY id FOR SHARE
            """)
    List<UUID> lockOffers(UUID listing, long version, UUID viewer, UUID active);

    // The composite FK ties the accepted offer to this listing, version and both participants.
    @Select("""
            SELECT t.buyer_id,t.status,
                   CASE t.status WHEN 'PENDING_CONFIRMATION' THEN t.reservation_due_at
                                 WHEN 'PENDING_COMPLETION' THEN t.completion_due_at END AS deadline,
                   t.completed_at,waiting.expires_at AS waiting_until
            FROM trades t JOIN offers accepted ON accepted.id=t.offer_id
            LEFT JOIN offers waiting ON waiting.listing_id=t.listing_id
                AND waiting.listing_version_no=t.listing_version_no AND waiting.buyer_id=#{viewer}
                AND waiting.status IN ('PENDING_SELLER','PENDING_BUYER')
            WHERE t.listing_id=#{listing} AND t.listing_version_no=#{version} AND t.seller_id=#{seller}
              AND accepted.status='ACCEPTED' AND accepted.current_round=t.accepted_round
              AND ((t.id=#{active} AND t.status IN ('PENDING_CONFIRMATION','RESERVED','PENDING_COMPLETION'))
                   OR (CAST(#{active} AS uuid) IS NULL AND t.status='COMPLETED' AND t.buyer_id=#{viewer}))
            FOR SHARE OF t
            """)
    Optional<Evidence> lockTrade(UUID listing, long version, UUID seller, UUID viewer, UUID active);
}
