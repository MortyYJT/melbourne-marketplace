package com.melbournemarketplace.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RecipientNotifications {
    record Position(Instant createdAt, UUID id) {}
    record Notice(UUID id, String type, UUID subjectId, Instant createdAt, Instant readAt) {}

    @Select("""
            <script>
            SELECT id, type, subject_id, created_at, read_at
            FROM notifications WHERE user_id = #{recipient}
            <if test="unread != null">
                <choose>
                    <when test="unread">AND read_at IS NULL</when>
                    <otherwise>AND read_at IS NOT NULL</otherwise>
                </choose>
            </if>
            <if test="after != null">AND (created_at, id) &lt; (#{after.createdAt}, #{after.id})</if>
            ORDER BY created_at DESC, id DESC LIMIT #{fetch}
            </script>
            """)
    List<Notice> page(UUID recipient, Boolean unread, Position after, int fetch);

    // Lock before sampling the clock. A concurrent reader sees the winner's timestamp without another update.
    @Select(value = """
            WITH owned AS (
                SELECT id, read_at FROM notifications
                WHERE user_id = #{recipient} AND id = #{id} FOR UPDATE
            ), marked AS (
                UPDATE notifications n SET read_at = clock_timestamp()
                FROM owned WHERE n.id = owned.id AND owned.read_at IS NULL
                RETURNING n.id
            )
            SELECT EXISTS (SELECT FROM marked) OR EXISTS (SELECT FROM owned WHERE read_at IS NOT NULL)
            """, affectData = true)
    boolean markRead(UUID recipient, UUID id);
}
