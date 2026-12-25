package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CurrentListings {
    record Current(UUID sellerId, String status, long contentVersion, long readVersion,
                   UUID activeTradeId, String saleSource, Instant publishedAt, Instant expiresAt) {}

    record Probe(UUID sellerId, long contentVersion, long readVersion, boolean available) {}

    // A speculative lookup must distinguish a missing listing from a restricted one.
    @Select("""
            SELECT seller_id,content_version,read_version,
                   status='AVAILABLE' AND expires_at > clock_timestamp() AS available
            FROM listings WHERE id=#{listing}
            """)
    Optional<Probe> probe(UUID listing);

    record Media(UUID photoId, int position, String imageKey, String thumbKey, Instant readyAt) {}

    @Select("""
            SELECT seller_id,status,content_version,read_version,active_trade_id,sale_source,published_at,expires_at
            FROM listings WHERE id=#{listing} FOR SHARE
            """)
    Optional<Current> lock(UUID listing);

    // Acquire locks in photo ID order. The outer query restores the seller's display order.
    @Select("""
            SELECT * FROM (
                SELECT i.photo_id,i.position,
                       CASE WHEN p.image_status='READY' THEN p.object_key END AS image_key,
                       CASE WHEN p.thumb_status='READY' AND i.position=1 THEN p.thumb_key END AS thumb_key,
                       p.ready_at
                FROM listing_version_images i JOIN photos p ON p.id=i.photo_id
                WHERE i.listing_id=#{listing} AND i.version_no=#{version} AND i.superseded_at IS NULL
                  AND p.owner_id=#{seller}
                ORDER BY p.id FOR SHARE OF p,i
            ) media ORDER BY position
            """)
    List<Media> lockMedia(UUID listing, long version, UUID seller);
}
