package com.melbournemarketplace.notification;

import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface BusinessNotifications {
    enum Node {
        N01(true), N02(true), N03(false), N04(true), N05(false), N06(false), N07(false),
        N08(true), N10(true), N11(true), N12(true), N13(true), N16(true), N18(true), N19(true),
        N21(false), N22(false), N23(false), N24(true), N25(false);

        public final boolean email;

        Node(boolean email) {
            this.email = email;
        }
    }

    record Notice(UUID id, UUID user, UUID source, String subjectType, UUID subject, Node node, String action) {
        public String businessKey() {
            return subjectType + ":" + subject + ":" + node + ":" + action + ":" + user;
        }
    }

    @Insert("""
            INSERT INTO notifications(id,user_id,event_id,business_key,type,subject_id,payload)
            VALUES (#{notice.id},#{notice.user},#{notice.source},#{key},#{notice.node},#{notice.subject},
                    jsonb_build_object('subjectType',#{notice.subjectType}::text,'actionId',#{notice.action}::text)
                    || CASE WHEN #{notice.node} IN ('N01','N02')
                            THEN jsonb_build_object('listingId',#{listing}::uuid,'windowMicros',#{windowMicros}::bigint)
                            ELSE '{}'::jsonb END)
            ON CONFLICT (user_id,business_key) DO NOTHING
            """)
    int record(Notice notice, String key, UUID listing, long windowMicros);

    @Insert("""
            INSERT INTO email_deliveries(id,notification_id,status,next_attempt_at)
            SELECT #{id},id,'PENDING',
                   CASE WHEN type IN ('N01','N02') THEN date_bin(width,created_at,timestamptz 'epoch') + width
                        ELSE clock_timestamp() END
            FROM notifications
            CROSS JOIN LATERAL (SELECT ((payload->>'windowMicros') || ' microseconds')::interval AS width) w
            WHERE id=#{notification}
            """)
    void queueEmail(UUID id, UUID notification);
}
