package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OfferNegotiations {
    record Parties(UUID listingId, UUID buyerId, UUID sellerId) {
        public boolean includes(UUID actor) {
            return buyerId.equals(actor) || sellerId.equals(actor);
        }
    }

    record State(UUID id, UUID buyerId, UUID sellerId, long listingVersionNo, String status,
                 long version, int currentRound, Instant expiresAt) {
        public boolean waiting() {
            return status.equals("PENDING_BUYER") || status.equals("PENDING_SELLER");
        }

        public boolean due(Instant now) {
            return waiting() && !now.isBefore(expiresAt);
        }
    }

    record Round(UUID actorId, long amountCents, Instant expiresAt) {}

    @Select("SELECT listing_id,buyer_id,seller_id FROM offers WHERE id=#{id}")
    Optional<Parties> locate(UUID id);

    @Select("""
            SELECT id,buyer_id,seller_id,listing_version_no,status,version,current_round,expires_at
            FROM offers WHERE id=#{id} AND listing_id=#{listing} FOR UPDATE
            """)
    Optional<State> lock(UUID listing, UUID id);

    // A lock wait can advance the pointer. Read the immutable round in the next statement.
    @Select("""
            SELECT actor_id,amount_cents,expires_at FROM offer_rounds
            WHERE offer_id=#{id} AND round_no=#{number}
            """)
    Round round(UUID id, int number);

    @Select("""
            SELECT offer_id FROM trades WHERE listing_id=#{listing} AND id=#{trade}
              AND listing_version_no=#{version} AND status IN ('PENDING_CONFIRMATION','RESERVED','PENDING_COMPLETION')
            FOR SHARE
            """)
    Optional<UUID> lockSelection(UUID listing, UUID trade, long version);

    @Insert("""
            INSERT INTO offer_rounds(offer_id,round_no,actor_id,action,amount_cents,message,occurred_at,expires_at)
            VALUES (#{id},#{number},#{actor},#{action},#{amount},#{message},#{now},#{deadline})
            """)
    void append(UUID id, int number, UUID actor, String action, long amount, String message, Instant now, Instant deadline);

    @Update("""
            UPDATE offers SET status=#{status},version=version+1,current_round=#{number},
                updated_at=#{now},expires_at=#{deadline}
            WHERE id=#{id} AND version=#{version} AND status IN ('PENDING_SELLER','PENDING_BUYER')
              AND expires_at>#{now}
            """)
    int advance(UUID id, long version, String status, int number, Instant now, Instant deadline);
}
