package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DraftListings {
    record State(String status, long contentVersion, long readVersion, long expiryGeneration,
                 UUID sellerId, Instant publishedAt, Instant expiresAt, String offlineReason) {}

    String STATE = """
            SELECT status, content_version, read_version, expiry_generation, seller_id, published_at, expires_at, offline_reason
            FROM listings WHERE id=#{listing}
            """;

    record OfferTarget(UUID sellerId, String status, UUID activeTradeId, long contentVersion, Instant expiresAt) {}
    record Price(String mode, long cents) {
        public boolean permits(long amount) {
            return mode.equals("NEGOTIABLE") ? amount > 0 : amount == cents;
        }
    }

    @Select("""
            SELECT seller_id,status,active_trade_id,content_version,expires_at
            FROM listings WHERE id=#{listing} FOR UPDATE
            """)
    Optional<OfferTarget> lockForOffer(UUID listing);

    // Read the version in a fresh statement after any wait for the mutable listing.
    @Select("""
            SELECT price_mode,price_cents FROM listing_versions
            WHERE listing_id=#{listing} AND version_no=#{version}
            """)
    Price price(UUID listing, long version);

    @Select(STATE + " AND seller_id=#{seller} FOR UPDATE")
    Optional<State> lockOwned(UUID listing, UUID seller);

    @Select(STATE + """
            AND status='AVAILABLE' AND expiry_generation=#{generation} AND expires_at=#{deadline}
            FOR UPDATE
            """)
    Optional<State> lockDue(UUID listing, long generation, Instant deadline);

    @Select("SELECT clock_timestamp()")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Instant decisionTime();

    @Update("""
            UPDATE listings SET status='OFFLINE',offline_reason=#{reason},expires_at=NULL,
                read_version=read_version+1,updated_at=#{now} WHERE id=#{listing}
            """)
    void withdraw(UUID listing, String reason, Instant now);

    @Update("""
            UPDATE listings SET status='SOLD',offline_reason=NULL,sale_source='MANUAL',
                read_version=read_version+1,updated_at=#{now} WHERE id=#{listing}
            """)
    void markSold(UUID listing, Instant now);

    @Select("""
            SELECT json_build_object(
                'title', title, 'description', description, 'categoryId', category_id, 'suburbId', suburb_id,
                'priceMode', price_mode, 'priceCents', price_cents, 'appearance', appearance,
                'functionStatus', function_status, 'functionNote', function_note, 'deliveryModes', delivery_modes,
                'brand', brand, 'model', model, 'originalPriceCents', original_price_cents,
                'photoIds', ARRAY(SELECT photo_id FROM listing_version_images
                    WHERE listing_id=#{listing} AND version_no=#{version} ORDER BY position))::text
            FROM listing_versions WHERE listing_id=#{listing} AND version_no=#{version}
            """)
    String content(UUID listing, long version);

    @Update("""
            UPDATE listings SET content_version=content_version+1, read_version=read_version+1,
                updated_at=clock_timestamp() WHERE id=#{listing}
            """)
    void advance(UUID listing);

    @Select("SELECT EXISTS(SELECT FROM listings WHERE id=#{listing} AND seller_id=#{seller})")
    boolean ownedBy(UUID listing, UUID seller);

    @Select("""
            SELECT concat_ws(' ',parent.name_en,parent.name_zh,child.name_en,child.name_zh)
            FROM categories child JOIN categories parent ON parent.id=child.parent_id
            WHERE child.id=#{id} AND child.enabled AND parent.enabled FOR SHARE OF child,parent
            """)
    Optional<String> lockCategory(UUID id);

    @Select("SELECT id FROM suburbs WHERE id=#{id} FOR SHARE")
    Optional<UUID> lockSuburb(UUID id);

    @Insert("INSERT INTO listings(id,seller_id,status) VALUES (#{listing},#{seller},'DRAFT')")
    void create(UUID listing, UUID seller);

    @Insert("""
            <script>
            INSERT INTO listing_versions(listing_id,version_no,title,description,category_id,suburb_id,
                    price_mode,price_cents,appearance,function_status,function_note,delivery_modes,
                    brand,model,original_price_cents,search_vector)
            VALUES (#{listing},#{version},#{d.title},#{d.description},#{d.categoryId},#{d.suburbId},
                    #{d.priceMode},#{d.priceCents},#{d.appearance},#{d.functionStatus},#{d.functionNote},
                    ARRAY[<foreach collection="d.deliveryModes" item="mode" separator=",">#{mode}</foreach>]::text[],
                    #{d.brand},#{d.model},#{d.originalPriceCents},CAST(#{vector} AS tsvector))
            </script>
            """)
    void insertVersion(UUID listing, long version, Draft d, String vector);

    String PHOTO_IDS = """
            <foreach collection="ids" item="photo" open="(" close=")" separator=",">#{photo}</foreach>
            """;

    @Select("""
            <script>
            SELECT id FROM photos WHERE owner_id=#{seller} AND id IN
            """ + PHOTO_IDS + " ORDER BY id FOR UPDATE</script>")
    List<UUID> lockPhotos(UUID seller, List<UUID> ids);

    @Select("""
            <script>
            SELECT count(*) FROM photos
            WHERE owner_id=#{seller} AND image_status='READY' AND thumb_status='READY'
              AND ready_at &lt;= (SELECT clock_timestamp()) AND id IN
            """ + PHOTO_IDS + "</script>")
    int readyCount(UUID seller, List<UUID> ids);

    @Update("""
            <script>
            UPDATE photos SET image_cleanup_at=NULL,thumb_cleanup_at=NULL
            WHERE owner_id=#{seller} AND (image_cleanup_at IS NOT NULL OR thumb_cleanup_at IS NOT NULL)
              AND id IN
            """ + PHOTO_IDS + "</script>")
    void retainPhotos(UUID seller, List<UUID> ids);

    @Insert("""
            INSERT INTO listing_version_images(listing_id,version_no,photo_id,position)
            VALUES (#{listing},#{version},#{photo},#{position})
            """)
    void bind(UUID listing, long version, UUID photo, int position);

    @Update("""
            UPDATE listing_version_images SET superseded_at=statement_timestamp()
            WHERE listing_id=#{listing} AND version_no=#{version} AND superseded_at IS NULL
            """)
    void supersede(UUID listing, long version);

    // Candidate times only. Cleanup must recheck all uses, including sales and historical offer covers.
    @Update("""
            UPDATE photos p SET
                image_cleanup_at=greatest(p.image_cleanup_at, i.superseded_at + #{historyDays} * interval '24 hours'),
                thumb_cleanup_at=greatest(p.thumb_cleanup_at, i.superseded_at + #{historyDays} * interval '24 hours')
            FROM listing_version_images i
            WHERE i.listing_id=#{listing} AND i.version_no=#{version} AND p.id=i.photo_id
              AND NOT EXISTS (SELECT FROM listing_version_images active
                              WHERE active.photo_id=p.id AND active.superseded_at IS NULL)
            """)
    void markHistoricalCandidates(UUID listing, long version, int historyDays);

    @Select("""
            SELECT count(*) BETWEEN 1 AND 9 AND min(position)=1 AND max(position)=count(*)
                   AND bool_and(superseded_at IS NULL)
            FROM listing_version_images WHERE listing_id=#{listing} AND version_no=#{version}
            """)
    boolean currentImages(UUID listing, long version);

    // Sample the database clock once, after the listing and all dependent rows have been locked.
    @Select(value = """
            UPDATE listings l SET status='AVAILABLE', offline_reason=NULL,
                published_at=CASE WHEN #{renew} THEN published_at ELSE stamp.now END,
                expires_at=stamp.now + #{seconds} * interval '1 second', updated_at=stamp.now,
                read_version=read_version+1, expiry_generation=expiry_generation+1
            FROM (SELECT clock_timestamp() AS now) stamp
            WHERE l.id=#{listing} AND (NOT #{renew} OR l.expires_at>stamp.now)
            RETURNING l.expires_at
            """, affectData = true)
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    Optional<Instant> resetClock(UUID listing, boolean renew, long seconds);
}
