package com.melbournemarketplace.listing;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface Catalog {
    String CATEGORY_VERSION = "categories-v1";
    String SUBURB_VERSION = "abs-2021-2gmel-v1";

    record Category(UUID id, UUID parentId, String nameZh, String nameEn) {}
    record Suburb(UUID id, String name, String postcode, String datasetVersion) {}

    @Select("""
            SELECT c.id, c.parent_id, c.name_zh, c.name_en
            FROM categories c LEFT JOIN categories parent ON parent.id=c.parent_id
            WHERE c.enabled AND (c.parent_id IS NULL OR parent.enabled)
            ORDER BY coalesce(parent.code,c.code) COLLATE "C", c.parent_id IS NOT NULL, c.code COLLATE "C"
            """)
    List<Category> categories();

    @Select("SELECT EXISTS (SELECT FROM suburbs WHERE id=#{id} AND dataset_version=#{version})")
    boolean supportsDistances(UUID id, String version);

    // The CBD has one display postcode and one additional lookup for the same centre.
    @Select("""
            SELECT id, name, postcode, dataset_version FROM suburbs
            WHERE dataset_version=#{version}
              AND (strpos(lower(name COLLATE "C"),lower(#{query} COLLATE "C"))>0
                   OR postcode=#{query} OR (#{query}='3004' AND code='SAL21640'))
            ORDER BY name COLLATE "C", postcode, code
            """)
    List<Suburb> suburbs(String version, String query);
}
