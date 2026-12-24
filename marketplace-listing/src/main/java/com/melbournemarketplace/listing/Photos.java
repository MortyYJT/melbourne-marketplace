package com.melbournemarketplace.listing;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface Photos {
    record Upload(UUID id, String objectKey, String thumbKey, String requestHash, String status) {}

    @Select("""
            SELECT id,object_key,thumb_key,request_hash,
                CASE WHEN image_status='READY' AND thumb_status='READY' AND ready_at<=clock_timestamp() THEN 'READY'
                     WHEN image_status='UPLOADING' AND thumb_status='UPLOADING' AND ready_at IS NULL THEN 'UPLOADING'
                     ELSE 'UNAVAILABLE' END AS status
            FROM photos WHERE owner_id=#{owner} AND request_key=#{key} FOR UPDATE
            """)
    Optional<Upload> lock(UUID owner, String key);

    @Insert("""
            INSERT INTO photos(id,owner_id,request_key,request_hash,object_key,thumb_key,
                               image_status,thumb_status,bytes,width,height)
            VALUES (#{photo.id},#{owner},#{key},#{photo.requestHash},#{photo.objectKey},#{photo.thumbKey},
                    'UPLOADING','UPLOADING',#{size},#{width},#{height})
            """)
    void register(UUID owner, String key, Upload photo, long size, int width, int height);

    @Update("""
            UPDATE photos SET image_status='READY', thumb_status='READY', ready_at=stamp.now,
                image_cleanup_at=stamp.now + #{hours} * interval '1 hour',
                thumb_cleanup_at=stamp.now + #{hours} * interval '1 hour'
            FROM (SELECT clock_timestamp() AS now) stamp
            WHERE id=#{photo.id} AND owner_id=#{owner} AND request_key=#{key} AND request_hash=#{photo.requestHash}
              AND object_key=#{photo.objectKey} AND thumb_key=#{photo.thumbKey}
              AND image_status='UPLOADING' AND thumb_status='UPLOADING' AND ready_at IS NULL
            """)
    int ready(UUID owner, String key, Upload photo, int hours);
}
