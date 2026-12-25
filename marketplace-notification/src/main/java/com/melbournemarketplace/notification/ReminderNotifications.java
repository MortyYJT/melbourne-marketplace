package com.melbournemarketplace.notification;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ReminderNotifications {
    record Notice(UUID id, UUID user, UUID source, String subjectType, UUID subject, String node, long generation) {
        public String businessKey() {
            return subjectType + ":" + subject + ":" + node + ":" + generation + ":" + user;
        }
    }

    @Insert("""
            INSERT INTO notifications(id,user_id,event_id,business_key,type,subject_id,payload,created_at)
            VALUES (#{notice.id},#{notice.user},#{notice.source},#{key},#{notice.node},#{notice.subject},
                    jsonb_build_object('subjectType',#{notice.subjectType}::text,'generation',#{notice.generation}),#{now})
            """)
    void record(Notice notice, String key, Instant now);

    @Insert("""
            INSERT INTO email_deliveries(id,notification_id,status,next_attempt_at,created_at)
            VALUES (#{id},#{notification},'PENDING',#{now},#{now})
            """)
    void queueEmail(UUID id, UUID notification, Instant now);

    record Email(UUID id, UUID user, UUID source, String subjectType, UUID subject, String node,
                 String generation, Instant createdAt) {}

    String EMAIL = """
            SELECT n.id,n.user_id,n.event_id,n.payload->>'subjectType' AS subject_type,n.subject_id,
                   n.type,n.payload->>'generation' AS generation,n.created_at
            FROM email_deliveries d JOIN notifications n ON n.id=d.notification_id
            WHERE d.batch_key=#{key} AND n.id::text=d.batch_key AND d.created_at=n.created_at
              AND n.type IN ('RESERVATION_LAST_2H','RESERVED_DAY_7','COMPLETION_LAST_24H','LISTING_LAST_3D')
              AND jsonb_typeof(n.payload->'generation')='number'
              AND n.business_key=(n.payload->>'subjectType')||':'||n.subject_id||':'||n.type||':'
                   ||(n.payload->>'generation')||':'||n.user_id
            """;

    @Select(EMAIL)
    Optional<Email> route(String key);

    @Select(EMAIL + " FOR SHARE OF n")
    Optional<Email> lockNotice(String key);
}
