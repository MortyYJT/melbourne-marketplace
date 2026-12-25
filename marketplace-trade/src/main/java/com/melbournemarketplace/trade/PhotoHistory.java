package com.melbournemarketplace.trade;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PhotoHistory {
    record Version(UUID listingId, long version, boolean cover) {}

    // The photo is already locked. Historical checks must not acquire earlier locks in the write order.
    @Select("""
            <script>
            SELECT EXISTS (
                SELECT FROM (VALUES
                    <foreach collection="versions" item="v" separator=",">
                        (#{v.listingId},#{v.version},#{v.cover})
                    </foreach>
                ) refs(listing_id,version_no,cover)
                WHERE EXISTS (SELECT FROM trades t WHERE t.listing_id=refs.listing_id
                    AND t.listing_version_no=refs.version_no AND t.status='COMPLETED')
                <if test="thumbnail">
                    OR (refs.cover AND EXISTS (SELECT FROM offers o WHERE o.listing_id=refs.listing_id
                        AND o.listing_version_no=refs.version_no))
                </if>
            )
            </script>
            """)
    boolean retains(List<Version> versions, boolean thumbnail);
}
