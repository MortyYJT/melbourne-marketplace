package com.melbournemarketplace.notification;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface EmailWork {
    record Slot(Instant at, String key, boolean freeze) {}

    // A page counts starting points, never members of a frozen key. Offers have their own pass.
    @Select("""
            <script>
            WITH starts AS (
                SELECT d.next_attempt_at AS at,coalesce(d.batch_key,min(n.id::text)) AS key,
                       d.batch_key IS NULL AS freeze
                FROM email_deliveries d JOIN notifications n ON n.id=d.notification_id
                WHERE d.status='PENDING' AND d.next_attempt_at &lt;= #{through}
                  AND (n.type IN ('N01','N02'))=#{offers}
                GROUP BY d.next_attempt_at,d.batch_key,n.user_id,n.type,n.payload->>'listingId',
                         n.payload->>'windowMicros',
                         CASE WHEN NOT #{offers} OR n.payload->>'listingId' IS NULL
                                   OR n.payload->>'windowMicros' IS NULL THEN n.id END
            )
            SELECT * FROM starts
            <if test="after != null">WHERE (at,key) > (#{after.at},#{after.key})</if>
            ORDER BY at,key LIMIT #{limit}
            </script>
            """)
    List<Slot> pending(boolean offers, Instant through, Slot after, int limit);

    @Select("""
            <script>
            SELECT min(lease_until) AS at,batch_key,false FROM email_deliveries
            WHERE status='SENDING' AND lease_until &lt;= #{through} AND batch_key IS NOT NULL
            GROUP BY batch_key
            <if test="after != null">HAVING (min(lease_until),batch_key) > (#{after.at},#{after.key})</if>
            ORDER BY at,batch_key LIMIT #{limit}
            </script>
            """)
    List<Slot> expired(Instant through, Slot after, int limit);

    @Select("""
            <script>
            SELECT min(created_at) AS at,batch_key,false FROM email_deliveries
            WHERE status='UNKNOWN' AND batch_key IS NOT NULL AND created_at &lt;= #{through}
              AND last_error IN ('UNCONFIRMED','LOOKUP_ONCE','LOOKUP_TWICE')
              AND (next_attempt_at IS NULL OR next_attempt_at &lt;= #{through})
            GROUP BY batch_key
            <if test="after != null">HAVING (min(created_at),batch_key) > (#{after.at},#{after.key})</if>
            ORDER BY at,batch_key LIMIT #{limit}
            </script>
            """)
    List<Slot> uncertain(Instant through, Slot after, int limit);
}
