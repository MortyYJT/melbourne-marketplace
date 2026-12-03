package com.melbournemarketplace.listing;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
interface ListingMapper {
    String COLUMNS = "id, seller_id, title, description, category, condition, price_cents, image_refs, suburb, "
            + "status, content_version, tradability_version, archived, created_at, updated_at, read_version";
    String FILTERS = """
            WHERE <choose><when test="mine">
                seller_id = #{owner}
                <if test="!q.includeArchived">AND NOT archived</if>
                <if test="q.status != null">AND status = #{q.status}</if>
            </when><otherwise>
                NOT archived AND status = #{status}
            </otherwise></choose>
            <if test="q.category != null">AND category = #{q.category}</if>
            <if test="q.condition != null">AND condition = #{q.condition}</if>
            <if test="q.suburb != null">AND lower(suburb) = lower(#{q.suburb})</if>
            <if test="q.minPriceCents != null">AND price_cents &gt;= #{q.minPriceCents}</if>
            <if test="q.maxPriceCents != null">AND price_cents &lt;= #{q.maxPriceCents}</if>
            """;

    @Insert("""
            INSERT INTO listings (id, seller_id, title, description, category, condition, price_cents,
                image_refs, suburb, status, content_version, tradability_version, archived, created_at, updated_at)
            VALUES (#{id}, #{owner}, #{input.title}, #{input.description}, #{input.category}, #{input.condition},
                #{input.priceCents}, #{input.imageRefs,jdbcType=ARRAY,typeHandler=com.melbournemarketplace.listing.mybatis.ImageRefsTypeHandler}, #{input.suburb}, 'DRAFT', 1, 0, false, now(), now())
            """)
    int insert(@Param("id") UUID id, @Param("owner") UUID owner, @Param("input") ListingInput input);

    @Select("SELECT " + COLUMNS + " FROM listings WHERE id=#{id}")
    @Options(timeout = 2)
    Listing find(UUID id);

    @Select("SELECT " + COLUMNS + " FROM listings WHERE id=#{id} FOR UPDATE")
    Listing lock(UUID id);

    @Select("<script>SELECT " + COLUMNS + " FROM listings " + FILTERS + """
            ORDER BY <choose>
                <when test="q.sort.toString() == 'PRICE_ASC'">price_cents ASC,</when>
                <when test="q.sort.toString() == 'PRICE_DESC'">price_cents DESC,</when>
            </choose> created_at DESC, id DESC LIMIT #{q.size} OFFSET #{offset}
            </script>
            """)
    List<Listing> page(@Param("q") ListingQuery query, @Param("mine") boolean mine,
                       @Param("owner") UUID owner, @Param("status") ListingStatus status, @Param("offset") int offset);

    @Select("<script>SELECT count(*) FROM listings " + FILTERS + "</script>")
    long count(@Param("q") ListingQuery query, @Param("mine") boolean mine, @Param("owner") UUID owner,
               @Param("status") ListingStatus status);

    @Update("""
            UPDATE listings SET title=COALESCE(#{patch.title}, title),
                description=COALESCE(#{patch.description}, description),
                category=COALESCE(#{patch.category}, category), condition=COALESCE(#{patch.condition}, condition),
                price_cents=COALESCE(#{patch.priceCents}, price_cents),
                image_refs=COALESCE(#{patch.imageRefs,jdbcType=ARRAY,typeHandler=com.melbournemarketplace.listing.mybatis.ImageRefsTypeHandler}, image_refs), suburb=COALESCE(#{patch.suburb}, suburb),
                content_version=content_version+1, updated_at=clock_timestamp()
            WHERE id=#{id} AND content_version=#{patch.expectedContentVersion}
            """)
    int update(@Param("id") UUID id, @Param("patch") ListingPatch patch);

    @Update("""
            UPDATE listings SET archived=true, content_version=content_version+1, updated_at=clock_timestamp()
            WHERE id=#{id} AND content_version=#{version}
            """)
    int archive(@Param("id") UUID id, @Param("version") long version);

    @Select("""
            SELECT EXISTS (SELECT 1 FROM idempotency_keys WHERE listing_id=#{id}
                AND status IN ('IN_PROGRESS', 'UNCERTAIN'))
            """)
    boolean hasUnfinishedCommand(UUID id);
}
