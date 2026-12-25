package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface HistoricListings {
    record Listing(UUID id, UUID sellerId, String status, long contentVersion, UUID activeTradeId, Instant expiresAt) {
        public String statusAt(Instant now) {
            return status.equals("AVAILABLE") && !now.isBefore(expiresAt) ? "OFFLINE" : status;
        }
    }

    record Version(UUID listingId, long number) {}
    record Summary(UUID listingId, long versionNo, String title, String priceMode, long priceCents, String appearance) {}
    record Cover(UUID listingId, long versionNo, UUID photoId, String thumbKey) {}

    @Select("""
            <script>
            SELECT id,seller_id,status,content_version,active_trade_id,expires_at FROM listings WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id FOR SHARE
            </script>
            """)
    List<Listing> lock(List<UUID> ids);

    String VERSIONS = """
            <foreach collection="versions" item="v" open="(" separator="," close=")">
                (#{v.listingId},#{v.number})
            </foreach>
            """;

    @Select("""
            <script>
            SELECT listing_id,version_no,title,price_mode,price_cents,appearance FROM listing_versions
            WHERE (listing_id,version_no) IN
            """ + VERSIONS + "</script>")
    List<Summary> summaries(List<Version> versions);

    // Historical covers survive supersession and deletion of the full-size object.
    @Select("""
            <script>
            SELECT i.listing_id,i.version_no,p.id,p.thumb_key FROM listing_version_images i
            JOIN listings l ON l.id=i.listing_id
            JOIN photos p ON p.id=i.photo_id AND p.owner_id=l.seller_id
            WHERE i.position=1 AND p.thumb_status='READY' AND p.ready_at &lt;= statement_timestamp()
              AND (i.listing_id,i.version_no) IN
            """ + VERSIONS + " ORDER BY p.id,i.listing_id,i.version_no FOR SHARE OF p,i</script>")
    List<Cover> lockCovers(List<Version> versions);
}
