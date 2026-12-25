package com.melbournemarketplace.search;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PublicSearch {
    record Filter(String q, UUID category, UUID suburb, Long radiusMeters, Long minPriceCents,
                  Long maxPriceCents, List<String> delivery, String sort) {}

    record Position(BigDecimal key, Instant time, UUID id) {}

    record Row(UUID id, String title, String priceMode, long priceCents, String appearance,
               UUID suburbId, Integer distanceMeters, long contentVersion, long readVersion,
               Instant publishedAt, Instant expiresAt, BigDecimal sortKey) {
        public Position position() {
            return new Position(sortKey, publishedAt, id);
        }
    }

    // All keysets descend. Negating ascending amounts or metres keeps the same tie comparison.
    @Select("""
            <script>
            WITH candidates AS (
                SELECT l.listing_id AS id,l.title,l.price_mode,l.price_cents,l.appearance,
                       l.suburb_id,l.content_version,l.read_version,l.published_at,l.expires_at,
                <choose>
                    <when test="filter.suburb != null">
                        CASE WHEN l.suburb_id=#{filter.suburb} THEN 0 ELSE d.distance_m END
                    </when>
                    <otherwise>NULL::integer</otherwise>
                </choose> AS distance_meters,
                <choose>
                    <when test="filter.sort == 'RELEVANCE' and expression != null">
                        ts_rank_cd(l.search_vector, CAST(#{expression} AS tsquery))::double precision::numeric
                    </when>
                    <otherwise>0::numeric</otherwise>
                </choose> AS relevance
                FROM live_listing_search l
                <if test="filter.suburb != null">
                    LEFT JOIN suburb_distances d ON d.origin_id=#{filter.suburb} AND d.target_id=l.suburb_id
                        AND d.dataset_version=#{dataset}
                </if>
                WHERE true
                <if test="expression != null">
                    AND l.search_vector @@ CAST(#{expression} AS tsquery)
                </if>
                <if test="filter.category != null">
                    AND (l.category_id=#{filter.category} OR l.parent_category_id=#{filter.category})
                </if>
                <if test="filter.minPriceCents != null">AND l.price_cents >= #{filter.minPriceCents}</if>
                <if test="filter.maxPriceCents != null">AND l.price_cents &lt;= #{filter.maxPriceCents}</if>
                <if test="!filter.delivery.isEmpty()">
                    AND l.delivery_modes &amp;&amp; ARRAY[
                    <foreach collection="filter.delivery" item="mode" separator=",">#{mode}</foreach>]::text[]
                </if>
            ), ordered AS (
                SELECT candidates.*,
                <choose>
                    <when test="filter.sort == 'PRICE_ASC'">-price_cents</when>
                    <when test="filter.sort == 'PRICE_DESC'">price_cents</when>
                    <when test="filter.sort == 'DISTANCE'">-distance_meters</when>
                    <otherwise>relevance</otherwise>
                </choose> AS sort_key
                FROM candidates
                WHERE true
                <if test="filter.suburb != null">AND distance_meters IS NOT NULL</if>
                <if test="filter.radiusMeters != null">AND distance_meters &lt;= #{filter.radiusMeters}</if>
            )
            SELECT id,title,price_mode,price_cents,appearance,suburb_id,distance_meters,
                   content_version,read_version,published_at,expires_at,sort_key
            FROM ordered
            <if test="after != null">
                WHERE (sort_key,published_at,id) &lt; (#{after.key},#{after.time},#{after.id})
            </if>
            ORDER BY sort_key DESC,published_at DESC,id DESC LIMIT #{fetch}
            </script>
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<Row> page(Filter filter, String expression, String dataset, Position after, int fetch);
}
