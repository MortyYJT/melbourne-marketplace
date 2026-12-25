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
                    jsonb_build_object('subjectType',#{notice.subjectType}::text,'generation',#{notice.generation})
                    || CASE WHEN #{notice.node}='RESERVED_DAY_3' THEN '{}'::jsonb
                            ELSE jsonb_build_object('jobId',#{job}::uuid,'sourceId',#{notice.source}::uuid) END,#{now})
            """)
    void record(Notice notice, String key, Instant now, UUID job);

    @Insert("""
            INSERT INTO email_deliveries(id,notification_id,status,next_attempt_at,created_at)
            VALUES (#{id},#{notification},'PENDING',#{now},#{now})
            """)
    void queueEmail(UUID id, UUID notification, Instant now);

    record Email(UUID id, UUID user, UUID source, String subjectType, UUID subject, String node,
                 String generation, Instant createdAt, String jobId) {}

    String EMAIL = """
            SELECT n.id,n.user_id,n.event_id,n.payload->>'subjectType' AS subject_type,n.subject_id,
                   n.type,n.payload->>'generation' AS generation,n.created_at,n.payload->>'jobId' AS job_id
            FROM email_deliveries d JOIN notifications n ON n.id=d.notification_id
            WHERE d.batch_key=#{key} AND n.id::text=d.batch_key AND d.created_at=n.created_at
              AND n.type IN ('RESERVATION_LAST_2H','RESERVED_DAY_7','COMPLETION_LAST_24H','LISTING_LAST_3D')
              AND jsonb_typeof(n.payload->'generation')='number'
              AND ((n.payload->'jobId' IS NULL AND n.payload->'sourceId' IS NULL)
                   OR (n.payload->>'jobId' IS NOT NULL AND n.payload->>'sourceId'=n.event_id::text))
              AND n.business_key=(n.payload->>'subjectType')||':'||n.subject_id||':'||n.type||':'
                   ||(n.payload->>'generation')||':'||n.user_id
            """;

    @Select(EMAIL)
    Optional<Email> route(String key);

    @Select(EMAIL + " FOR SHARE OF n")
    Optional<Email> lockNotice(String key);

    // Older notices have no saved trigger pair. A source shared by both parties is valid only for one job.
    @Select("""
            SELECT NOT EXISTS (SELECT FROM notifications WHERE event_id=#{source}
                AND (subject_id,type,payload->>'subjectType',payload->>'generation')
                   IS DISTINCT FROM (#{subject},#{node},#{subjectType},#{generation}))
            """)
    boolean unambiguousSource(Email email);
}
