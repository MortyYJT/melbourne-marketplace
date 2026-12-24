package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingNegotiations {
    record Ended(UUID id, UUID buyerId, long version, int currentRound) {}

    @Select("""
            SELECT EXISTS(SELECT FROM offers WHERE listing_id=#{listing}
                AND status IN ('PENDING_SELLER','PENDING_BUYER'))
            """)
    boolean hasOpenOffers(UUID listing);

    @Select("""
            SELECT id FROM offers WHERE listing_id=#{listing} AND status IN ('PENDING_SELLER','PENDING_BUYER')
            ORDER BY id FOR UPDATE
            """)
    List<UUID> lockWaiting(UUID listing);

    @Select(value = """
            UPDATE offers SET status=#{outcome}, version=version+1, updated_at=#{now}
            WHERE listing_id=#{listing} AND status IN ('PENDING_SELLER','PENDING_BUYER')
              AND ((#{outcome}='EXPIRED' AND expires_at<=#{now}) OR (#{outcome}='CLOSED' AND expires_at>#{now}))
            RETURNING id,buyer_id,version,current_round
            """, affectData = true)
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    List<Ended> endWaiting(UUID listing, String outcome, Instant now);

    // Locate the latest trade without filtering out newer cancellations or reservations.
    @Select("""
            SELECT id FROM offers WHERE listing_id=#{listing} AND status='ACCEPTED'
              AND id=(SELECT offer_id FROM trades WHERE listing_id=#{listing} ORDER BY created_at DESC,id DESC LIMIT 1)
            FOR UPDATE
            """)
    Optional<UUID> lockLatestAcceptedOffer(UUID listing);

    @Select("""
            SELECT t.ended_at FROM trades t JOIN offers o ON o.id=t.offer_id
            WHERE t.listing_id=#{listing} AND t.seller_id=#{seller} AND t.offer_id=#{offer}
              AND t.listing_version_no=#{version} AND t.created_at>=#{published}
              AND o.status='ACCEPTED' AND o.current_round=t.accepted_round
              AND o.listing_id=t.listing_id AND o.seller_id=t.seller_id AND o.buyer_id=t.buyer_id
              AND t.status='CLOSED' AND t.ended_at>=t.completion_due_at
              AND num_nonnulls(t.buyer_confirmed_at,t.seller_confirmed_at)=1
              AND NOT EXISTS (SELECT FROM trades other WHERE other.listing_id=t.listing_id AND other.id<>t.id
                  AND (other.created_at>=t.created_at OR other.status IN
                      ('PENDING_CONFIRMATION','RESERVED','PENDING_COMPLETION','COMPLETED')))
            FOR UPDATE OF t
            """)
    Optional<Instant> lockTimeout(UUID listing, UUID seller, UUID offer, long version, Instant published);
}
