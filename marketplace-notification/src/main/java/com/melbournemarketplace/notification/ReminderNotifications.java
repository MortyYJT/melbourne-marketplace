package com.melbournemarketplace.notification;

import java.time.Instant;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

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
}
