package com.melbournemarketplace.listing;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface SuburbMapper extends Suburbs {
    @Override
    @Insert("""
            INSERT INTO suburbs (id, code, name, postcode, dataset_version, latitude, longitude)
            VALUES (#{id}, #{code}, #{name}, #{postcode}, #{datasetVersion}, #{latitude}, #{longitude})
            """)
    void add(UUID id, String code, String name, String postcode, String datasetVersion,
             double latitude, double longitude);

    @Override
    @Select("SELECT EXISTS (SELECT FROM suburbs WHERE id=#{id})")
    boolean exists(UUID id);
}
