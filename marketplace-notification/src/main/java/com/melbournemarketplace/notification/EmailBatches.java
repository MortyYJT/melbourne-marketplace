package com.melbournemarketplace.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EmailBatches {
    record Candidate(Instant due, UUID task, UUID notification) {}

    // A page limits starting points only. A busy group can be passed with the same cursor.
    @Select("""
            <script>
            SELECT next_attempt_at,id,notification_id FROM email_deliveries
            WHERE status='PENDING' AND batch_key IS NULL AND next_attempt_at &lt;= statement_timestamp()
            <if test="after != null">AND (next_attempt_at,id) > (#{after.due},#{after.task})</if>
            ORDER BY next_attempt_at,id LIMIT #{limit}
            </script>
            """)
    List<Candidate> due(Candidate after, int limit);

    // NOWAIT rejects the entire snapshot on contention. Never skip a locked sibling or
    // include a late arrival if another transaction has already frozen the starting row.
    @Update("""
            WITH anchor AS (
                SELECT n.id,n.user_id,n.type,n.payload,d.next_attempt_at
                FROM email_deliveries d JOIN notifications n ON n.id=d.notification_id
                WHERE d.notification_id=#{notification} AND d.status='PENDING'
                  AND d.batch_key IS NULL AND d.next_attempt_at<=statement_timestamp()
            ), locked AS (
                SELECT d.id,d.notification_id FROM anchor a
                JOIN email_deliveries d ON d.next_attempt_at=a.next_attempt_at
                JOIN notifications n ON n.id=d.notification_id
                WHERE d.status='PENDING' AND d.batch_key IS NULL
                  AND (n.id=a.id OR (a.type IN ('N01','N02') AND n.type=a.type AND n.user_id=a.user_id
                       AND n.payload->>'listingId'=a.payload->>'listingId'
                       AND n.payload->>'windowMicros'=a.payload->>'windowMicros'))
                ORDER BY d.id FOR UPDATE OF d NOWAIT
            ), batch AS (
                SELECT CASE WHEN count(*)=1 THEN #{notification}::text ELSE #{groupKey} END AS key
                FROM locked HAVING bool_or(notification_id=#{notification})
            )
            UPDATE email_deliveries d SET batch_key=batch.key
            FROM locked,batch WHERE d.id=locked.id
            """)
    void assign(UUID notification, String groupKey);

    @Select("SELECT batch_key FROM email_deliveries WHERE notification_id=#{notification}")
    String key(UUID notification);

    @Select("SELECT notification_id FROM email_deliveries WHERE batch_key=#{key} ORDER BY id")
    List<UUID> members(String key);
}
