package com.melbournemarketplace.trade;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface OfferHistory {
    record Position(Instant createdAt, UUID id) {}
    record Reference(UUID id, UUID listingId, Instant createdAt) {}
    record Offer(UUID id, UUID listingId, UUID buyerId, UUID sellerId, long listingVersionNo,
                 long version, int currentRound, String status, Instant expiresAt) {}
    record Round(UUID offerId, int roundNo, UUID actorId, String action, long amountCents,
                 String message, Instant occurredAt, Instant expiresAt) {}
    record Selection(UUID id, UUID listingId, long listingVersionNo, UUID offerId, Instant pendingDeadline) {}

    @Select("""
            SELECT id,listing_id,created_at FROM offers
            WHERE id=#{id} AND (buyer_id=#{viewer} OR seller_id=#{viewer})
            """)
    Optional<Reference> locate(UUID id, UUID viewer);

    @Select("""
            <script>
            SELECT id,listing_id,created_at FROM offers
            <choose>
                <when test="listing == null">WHERE buyer_id=#{viewer}</when>
                <otherwise>WHERE listing_id=#{listing} AND seller_id=#{viewer}</otherwise>
            </choose>
            <if test="after != null">AND (created_at,id) &lt; (#{after.createdAt},#{after.id})</if>
            ORDER BY created_at DESC,id DESC LIMIT #{fetch}
            </script>
            """)
    List<Reference> page(UUID viewer, UUID listing, Position after, int fetch);

    String IDS = """
            <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            """;

    @Select("""
            <script>
            SELECT id,listing_id,buyer_id,seller_id,listing_version_no,version,current_round,status,expires_at
            FROM offers WHERE (buyer_id=#{viewer} OR seller_id=#{viewer}) AND id IN
            """ + IDS + " ORDER BY id FOR SHARE</script>")
    List<Offer> lock(UUID viewer, List<UUID> ids);

    @Select("""
            <script>
            SELECT offer_id,round_no,actor_id,action,amount_cents,message,occurred_at,expires_at
            FROM offer_rounds WHERE offer_id IN
            """ + IDS + " ORDER BY offer_id,round_no</script>")
    List<Round> rounds(List<UUID> ids);

    // The caller holds each listing. The pointer must still identify an active selection of another offer.
    @Select("""
            <script>
            SELECT t.id,t.listing_id,t.listing_version_no,t.offer_id,
                   CASE WHEN t.status='PENDING_CONFIRMATION' THEN t.reservation_due_at END AS pending_deadline
            FROM trades t
            JOIN offers o ON o.id=t.offer_id AND o.status='ACCEPTED' AND o.current_round=t.accepted_round
            WHERE t.status IN ('PENDING_CONFIRMATION','RESERVED','PENDING_COMPLETION') AND t.id IN
            """ + IDS + " ORDER BY t.id FOR SHARE OF t</script>")
    List<Selection> selections(List<UUID> ids);
}
