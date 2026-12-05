package com.melbournemarketplace.listing;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface PhotoMapper {
    /** Serialises quota checks and inserts; uploads are rare, so a global lock costs nothing. */
    @Select("SELECT 1 FROM (SELECT pg_advisory_xact_lock(7013)) AS locked")
    int lockQuota();

    @Select("""
            SELECT id, seller_id, request_hash, bytes, width, height FROM listing_photos
            WHERE seller_id=#{seller} AND request_key=#{key}
            """)
    PhotoRow findByKey(@Param("seller") UUID seller, @Param("key") UUID key);

    @Select("SELECT count(*) FROM listing_photos WHERE seller_id=#{seller}")
    int countBySeller(@Param("seller") UUID seller);

    @Select("SELECT COALESCE(sum(bytes), 0) FROM listing_photos")
    long totalBytes();

    @Insert("""
            INSERT INTO listing_photos (id, seller_id, request_key, request_hash, bytes, width, height)
            VALUES (#{id}, #{seller}, #{key}, #{hash}, #{bytes}, #{width}, #{height})
            """)
    void insert(@Param("id") UUID id, @Param("seller") UUID seller, @Param("key") UUID key,
                @Param("hash") String hash, @Param("bytes") int bytes, @Param("width") int width,
                @Param("height") int height);

    /**
     * Photos older than the grace period that no listing still needs. A listing needs its photos
     * unless it was archived more than 30 days ago (archive is final in v1, but the owner can
     * still read an archived listing for a while).
     */
    @Select("""
            WITH needed AS (
                SELECT DISTINCT ref FROM listings, unnest(image_refs) AS ref
                WHERE NOT archived OR updated_at > clock_timestamp() - interval '30 days')
            SELECT p.id FROM listing_photos p
            WHERE p.created_at < clock_timestamp() - interval '24 hours'
                AND NOT EXISTS (SELECT 1 FROM needed WHERE needed.ref = 'p/' || p.id || '.jpg')
            ORDER BY p.created_at LIMIT 500
            """)
    List<UUID> expiredUnreferenced();

    @Delete("DELETE FROM listing_photos WHERE id=#{id}")
    void delete(@Param("id") UUID id);

    @Select("SELECT id FROM listing_photos")
    List<UUID> allIds();
}
