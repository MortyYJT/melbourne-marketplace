package com.melbournemarketplace.listing;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface Favorites {
    @Select("SELECT id FROM listings WHERE id=#{listing} FOR UPDATE")
    Optional<UUID> lockListing(UUID listing);

    @Select("SELECT EXISTS(SELECT FROM favorites WHERE user_id=#{user} AND listing_id=#{listing})")
    boolean saved(UUID user, UUID listing);

    @Insert("""
            INSERT INTO favorites(user_id,listing_id)
            SELECT #{user},id FROM listings
            WHERE id=#{listing} AND status='AVAILABLE' AND expires_at>clock_timestamp()
            """)
    int saveAvailable(UUID user, UUID listing);

    @Delete("DELETE FROM favorites WHERE user_id=#{user} AND listing_id=#{listing}")
    void remove(UUID user, UUID listing);
}
