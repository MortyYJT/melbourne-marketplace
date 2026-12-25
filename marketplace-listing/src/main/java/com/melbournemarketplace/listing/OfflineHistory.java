package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface OfflineHistory {
    // The original version can still be identified after an offline edit or a later publication.
    @Select("""
            SELECT l.seller_id FROM listings l JOIN listing_versions v ON v.listing_id=l.id
            WHERE l.id=#{listing} AND v.version_no=#{content} AND v.created_at<=#{at}
              AND NOT EXISTS (SELECT FROM listing_versions newer WHERE newer.listing_id=l.id
                              AND newer.version_no>#{content} AND newer.created_at<#{at})
              AND #{generation}>=2 AND #{generation}<=l.expiry_generation
              AND #{read}>#{generation} AND #{read}<=l.read_version
              AND l.read_version-#{read}>=l.expiry_generation-#{generation}+l.content_version-#{content}
              AND (l.expiry_generation>#{generation} OR
                   (l.status='OFFLINE' AND l.offline_reason='EXPIRED'
                    AND l.read_version-#{read}=l.content_version-#{content}))
            """)
    UUID expiredSeller(UUID listing, long content, long read, long generation, Instant at);

    @Select("""
            SELECT offline_reason FROM listings WHERE id=#{listing} AND status='OFFLINE' AND updated_at=#{at}
            """)
    String currentReason(UUID listing, Instant at);
}
