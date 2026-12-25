package com.melbournemarketplace.listing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CleanupPhotos {
    record Candidate(UUID id, boolean thumbnail, Instant dueAt) {}
    record Locked(String objectKey, String status, Instant readyAt, Instant dueAt) {}
    record Usage(UUID listingId, long version, boolean cover, boolean currentVersion, Instant supersededAt) {}

    // An unlocked shortlist is only a hint. Never claim several files in the same transaction.
    @Select("""
            <script>
            SELECT id,thumbnail,due_at FROM (
                SELECT id,false AS thumbnail,image_cleanup_at AS due_at FROM photos
                WHERE image_status IN ('READY','DELETING') AND image_cleanup_at&lt;=statement_timestamp()
                  AND ready_at IS NOT NULL AND thumb_status&lt;>'UPLOADING'
                UNION ALL
                SELECT id,true,thumb_cleanup_at FROM photos
                WHERE thumb_status IN ('READY','DELETING') AND thumb_cleanup_at&lt;=statement_timestamp()
                  AND ready_at IS NOT NULL AND image_status&lt;>'UPLOADING'
            ) candidates
            <if test="after != null">
                WHERE (due_at,id,thumbnail) > (#{after.dueAt},#{after.id},#{after.thumbnail})
            </if>
            ORDER BY due_at,id,thumbnail LIMIT #{limit}
            </script>
            """)
    List<Candidate> candidates(int limit, Candidate after);

    @Select("""
            SELECT CASE WHEN #{thumbnail} THEN thumb_key ELSE object_key END AS object_key,
                   CASE WHEN #{thumbnail} THEN thumb_status ELSE image_status END AS status,
                   ready_at, CASE WHEN #{thumbnail} THEN thumb_cleanup_at ELSE image_cleanup_at END AS due_at
            FROM photos WHERE id=#{id} AND ready_at IS NOT NULL
                AND image_status<>'UPLOADING' AND thumb_status<>'UPLOADING'
            FOR UPDATE
            """)
    Optional<Locked> lock(Candidate file);

    // New statement after the lock wait so a committed binding is visible at READ COMMITTED.
    @Select("""
            SELECT i.listing_id,i.version_no,i.position=1 AS cover,
                   i.version_no=l.content_version AS current_version,i.superseded_at
            FROM listing_version_images i JOIN listings l ON l.id=i.listing_id
            WHERE i.photo_id=#{id}
            """)
    List<Usage> usages(UUID id);

    @Update("""
            <script>
            UPDATE photos SET
            <choose>
                <when test="file.thumbnail">thumb_status=#{status},thumb_cleanup_at=#{next}</when>
                <otherwise>image_status=#{status},image_cleanup_at=#{next}</otherwise>
            </choose>
            WHERE id=#{file.id}
            </script>
            """)
    void schedule(Candidate file, String status, Instant next);

    @Update("""
            <script>
            UPDATE photos SET
            <choose>
                <when test="file.thumbnail">
                    thumb_status='DELETED',thumb_cleanup_at=NULL
                    WHERE thumb_status='DELETING' AND thumb_key=#{key}
                </when>
                <otherwise>
                    image_status='DELETED',image_cleanup_at=NULL
                    WHERE image_status='DELETING' AND object_key=#{key}
                </otherwise>
            </choose>
            AND id=#{file.id}
            </script>
            """)
    int finish(Candidate file, String key);
}
