package com.melbournemarketplace.listing;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface DraftListings {
    @Select("SELECT EXISTS(SELECT FROM listings WHERE id=#{listing} AND seller_id=#{seller})")
    boolean ownedBy(UUID listing, UUID seller);

    @Select("""
            SELECT child.id FROM categories child JOIN categories parent ON parent.id=child.parent_id
            WHERE child.id=#{id} AND child.enabled AND parent.enabled FOR SHARE OF child,parent
            """)
    Optional<UUID> lockCategory(UUID id);

    @Select("SELECT id FROM suburbs WHERE id=#{id} FOR SHARE")
    Optional<UUID> lockSuburb(UUID id);

    @Insert("INSERT INTO listings(id,seller_id,status) VALUES (#{listing},#{seller},'DRAFT')")
    void create(UUID listing, UUID seller);

    @Insert("""
            <script>
            INSERT INTO listing_versions(listing_id,version_no,title,description,category_id,suburb_id,
                    price_mode,price_cents,appearance,function_status,function_note,delivery_modes,
                    brand,model,original_price_cents)
            VALUES (#{listing},1,#{d.title},#{d.description},#{d.categoryId},#{d.suburbId},
                    #{d.priceMode},#{d.priceCents},#{d.appearance},#{d.functionStatus},#{d.functionNote},
                    ARRAY[<foreach collection="d.deliveryModes" item="mode" separator=",">#{mode}</foreach>]::text[],
                    #{d.brand},#{d.model},#{d.originalPriceCents})
            </script>
            """)
    void firstVersion(UUID listing, Draft d);

    String PHOTO_IDS = """
            <foreach collection="ids" item="photo" open="(" close=")" separator=",">#{photo}</foreach>
            """;

    @Select("""
            <script>
            SELECT id FROM photos WHERE owner_id=#{seller} AND id IN
            """ + PHOTO_IDS + " ORDER BY id FOR UPDATE</script>")
    List<UUID> lockPhotos(UUID seller, List<UUID> ids);

    @Update("""
            <script>
            UPDATE photos SET image_cleanup_at=NULL,thumb_cleanup_at=NULL
            WHERE owner_id=#{seller} AND image_status='READY' AND thumb_status='READY'
              AND ready_at &lt;= clock_timestamp() AND id IN
            """ + PHOTO_IDS + "</script>")
    int retainReadyPhotos(UUID seller, List<UUID> ids);

    @Insert("""
            INSERT INTO listing_version_images(listing_id,version_no,photo_id,position)
            VALUES (#{listing},1,#{photo},#{position})
            """)
    void bind(UUID listing, UUID photo, int position);
}
