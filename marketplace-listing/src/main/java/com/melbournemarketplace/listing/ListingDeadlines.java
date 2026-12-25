package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingDeadlines {
    record Due(UUID id, long expiryGeneration, Instant expiresAt) {}

    @Select("""
            <script>
            SELECT id, expiry_generation, expires_at FROM listings
            WHERE status='AVAILABLE' AND expires_at &lt;= #{cutoff}
            <if test="after != null">
                AND (expires_at, id) > (#{after.expiresAt}, #{after.id})
            </if>
            ORDER BY expires_at, id LIMIT #{limit}
            </script>
            """)
    List<Due> page(Instant cutoff, Due after, int limit);
}
