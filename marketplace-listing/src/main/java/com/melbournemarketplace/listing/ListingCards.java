package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingCards {
    record Position(Instant time, UUID id) {}

    record Row(UUID id, Instant sortTime, String status, String title, String priceMode, Long priceCents,
               String appearance, UUID suburbId, long contentVersion, long readVersion,
               Instant publishedAt, Instant expiresAt) {}

    record Cover(UUID listingId, UUID photoId, String thumbKey) {}

    // Use one statement timestamp for both the status filter and the visible status.
    @Select("""
            <script>
            WITH scoped AS (
                SELECT l.id,
                    <choose>
                        <when test="favorites">f.created_at</when>
                        <otherwise>l.created_at</otherwise>
                    </choose> AS sort_time,
                    CASE WHEN l.status='AVAILABLE' AND l.expires_at &lt;= statement_timestamp()
                         THEN 'OFFLINE' ELSE l.status END AS status,
                    l.content_version,l.read_version,l.published_at,l.expires_at
                FROM listings l
                <choose>
                    <when test="favorites">
                        JOIN favorites f ON f.listing_id=l.id WHERE f.user_id=#{user}
                    </when>
                    <otherwise>WHERE l.seller_id=#{user}</otherwise>
                </choose>
            ), page AS (
                SELECT * FROM scoped WHERE true
                <if test="status != null">AND status=#{status}</if>
                <if test="after != null">AND (sort_time,id) &lt; (#{after.time},#{after.id})</if>
                ORDER BY sort_time DESC,id DESC LIMIT #{fetch}
            )
            SELECT p.id,p.sort_time,p.status,v.title,v.price_mode,v.price_cents,v.appearance,v.suburb_id,
                   p.content_version,p.read_version,p.published_at,p.expires_at
            FROM page p LEFT JOIN listing_versions v ON v.listing_id=p.id AND v.version_no=p.content_version
                AND (NOT #{favorites} OR p.status='AVAILABLE')
            ORDER BY p.sort_time DESC,p.id DESC
            </script>
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<Row> page(UUID user, boolean favorites, String status, Position after, int fetch);

    String IDS = """
            <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
            """;

    @Select("""
            <script>
            SELECT l.id FROM listings l
            <if test="favorites">JOIN favorites f ON f.listing_id=l.id AND f.user_id=#{user}</if>
            WHERE l.id IN
            """ + IDS + """
            <if test="!favorites">AND l.seller_id=#{user}</if>
            ORDER BY l.id FOR SHARE OF l
            <if test="favorites">,f</if>
            </script>
            """)
    List<UUID> lockListings(UUID user, boolean favorites, List<UUID> ids);

    @Select("""
            <script>
            SELECT id FROM listings WHERE status='AVAILABLE' AND expires_at>statement_timestamp() AND id IN
            """ + IDS + """
            ORDER BY id FOR SHARE
            </script>
            """)
    List<UUID> lockPublic(List<UUID> ids);

    @Select("""
            <script>
            SELECT l.id,i.photo_id,p.thumb_key
            FROM listings l JOIN listing_version_images i ON i.listing_id=l.id AND i.version_no=l.content_version
                AND i.position=1 AND i.superseded_at IS NULL
            JOIN photos p ON p.id=i.photo_id AND p.owner_id=l.seller_id
            WHERE l.id IN
            """ + IDS + """
              AND p.thumb_status='READY' AND p.ready_at &lt;= statement_timestamp()
            <if test="favorites">AND l.status='AVAILABLE' AND l.expires_at > statement_timestamp()</if>
            ORDER BY p.id,l.id FOR SHARE OF p,i
            </script>
            """)
    List<Cover> lockCovers(boolean favorites, List<UUID> ids);
}
