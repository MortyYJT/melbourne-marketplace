package com.melbournemarketplace.notification;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface EmailDeliveries {
    record Candidate(Instant at, String key) {}

    // Page distinct keys. Even a locked group larger than the page occupies only one position.
    @Select("""
            <script>
            SELECT min(next_attempt_at), batch_key FROM email_deliveries
            WHERE status='PENDING' AND batch_key IS NOT NULL AND next_attempt_at &lt;= statement_timestamp()
            GROUP BY batch_key
            <if test="after != null">HAVING (min(next_attempt_at),batch_key) > (#{after.at},#{after.key})</if>
            ORDER BY min(next_attempt_at),batch_key LIMIT #{limit}
            </script>
            """)
    List<Candidate> due(Candidate after, int limit);

    @Select("""
            <script>
            SELECT min(lease_until), batch_key FROM email_deliveries
            WHERE status='SENDING' AND batch_key IS NOT NULL AND lease_until &lt;= statement_timestamp()
            GROUP BY batch_key
            <if test="after != null">HAVING (min(lease_until),batch_key) > (#{after.at},#{after.key})</if>
            ORDER BY min(lease_until),batch_key LIMIT #{limit}
            </script>
            """)
    List<Candidate> expired(Candidate after, int limit);

    @Update("SET LOCAL lock_timeout = '250ms'")
    void limitWait();

    @Select("SELECT clock_timestamp()")
    Instant now();

    record Member(UUID notice, UUID recipient, String type, String listing, String width, long createdMicros,
                  String status, int attempts, Instant due, UUID owner, Instant until, String reason,
                  String reference, Instant sent, Long generation) {
        public State state() {
            return new State(status, attempts, due, owner, until, reason, reference, sent);
        }
    }

    // No eligibility predicates here. Even a single out-of-step member must veto the transition.
    @Select("""
            SELECT n.id,n.user_id,n.type,n.payload->>'listingId' AS listing,n.payload->>'windowMicros' AS width,
                   (extract(epoch FROM n.created_at)*1000000)::bigint,
                   d.status,d.attempts,d.next_attempt_at,d.lease_owner,d.lease_until,d.last_error,d.provider_id,d.sent_at,
                   CASE WHEN pg_input_is_valid(n.payload->>'generation','bigint')
                        THEN (n.payload->>'generation')::bigint END AS generation
            FROM email_deliveries d JOIN notifications n ON n.id=d.notification_id
            WHERE d.batch_key=#{key} ORDER BY d.id FOR UPDATE OF d
            """)
    List<Member> lock(String key);

    record State(String status, int attempts, Instant due, UUID owner, Instant until, String reason,
                 String reference, Instant sent) {
        public boolean ownedBy(UUID token, Instant now) {
            return owner != null && owner.equals(token) && now.isBefore(until);
        }
    }

    @Update("""
            UPDATE email_deliveries SET status=#{state.status}, attempts=#{state.attempts},
                next_attempt_at=#{state.due},lease_owner=#{state.owner},lease_until=#{state.until},
                last_error=#{state.reason},provider_id=#{state.reference},sent_at=#{state.sent}
            WHERE batch_key=#{key}
            """)
    int save(String key, State state);
}
