package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReminderJobs {
    record Job(UUID id, String subjectType, UUID subjectId, String node, long generation, Instant dueAt,
               Instant validUntil, String status, Instant nextAttemptAt, Instant leaseUntil, UUID triggerSourceId) {
        public ReminderDue signal(UUID eventId) {
            return new ReminderDue(eventId, subjectType, subjectId, node, generation, dueAt, validUntil);
        }

        public boolean finished() {
            return status.equals("TRIGGERED") || status.equals("SKIPPED");
        }

        public boolean deferred(Instant now) {
            return now.isBefore(dueAt)
                    || (leaseUntil != null && now.isBefore(leaseUntil))
                    || (nextAttemptAt != null && now.isBefore(nextAttemptAt))
                    || (status.equals("FAILED") && nextAttemptAt == null);
        }
    }

    record Candidate(UUID id, Instant clock) {}

    // Discovery never takes a job lock ahead of the listing and trade.
    @Select("""
            <script>
            SELECT id,due_at AS clock FROM reminder_jobs
            WHERE status='PENDING' AND due_at &lt;= #{cutoff} AND created_at &lt;= #{cutoff}
              AND (next_attempt_at IS NULL OR next_attempt_at &lt;= #{cutoff})
            <if test="after != null">AND (due_at,id) > (#{after.clock},#{after.id})</if>
            ORDER BY due_at,id LIMIT #{limit}
            </script>
            """)
    List<Candidate> pending(Instant cutoff, Candidate after, int limit);

    @Select("""
            <script>
            SELECT id,lease_until AS clock FROM reminder_jobs
            WHERE status='PROCESSING' AND lease_until &lt;= #{cutoff} AND due_at &lt;= #{cutoff}
              AND created_at &lt;= #{cutoff} AND (next_attempt_at IS NULL OR next_attempt_at &lt;= #{cutoff})
            <if test="after != null">AND (lease_until,id) > (#{after.clock},#{after.id})</if>
            ORDER BY lease_until,id LIMIT #{limit}
            </script>
            """)
    List<Candidate> abandoned(Instant cutoff, Candidate after, int limit);

    // The retry index covers PENDING only. Seek FAILED rows by primary key and leave parked failures alone.
    @Select("""
            <script>
            SELECT id,next_attempt_at AS clock FROM reminder_jobs
            WHERE status='FAILED' AND next_attempt_at &lt;= #{cutoff}
              AND due_at &lt;= #{cutoff} AND created_at &lt;= #{cutoff}
            <if test="after != null">AND id > #{after.id}</if>
            ORDER BY id LIMIT #{limit}
            </script>
            """)
    List<Candidate> retryable(Instant cutoff, Candidate after, int limit);

    @Update("SET LOCAL lock_timeout = '25ms'")
    void limitScanWait();

    String SELECT_JOB = """
            SELECT id,subject_type,subject_id,node,generation,due_at,valid_until,status,next_attempt_at,lease_until,
                   trigger_source_id
            FROM reminder_jobs
            """;

    @Select(SELECT_JOB + " WHERE id=#{id}")
    Optional<Job> find(UUID id);

    @Select(SELECT_JOB + """
            WHERE subject_type=#{subjectType} AND subject_id=#{subjectId} AND node=#{node} AND generation=#{generation}
            """)
    Optional<Job> findSignal(ReminderDue signal);

    @Select(SELECT_JOB + " WHERE id=#{id} FOR UPDATE")
    Optional<Job> lock(UUID id);

    @Update("""
            UPDATE reminder_jobs SET status=#{status},trigger_source_id=#{source},
                next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL
            WHERE id=#{job.id} AND status=#{job.status} AND status IN ('PENDING','FAILED','PROCESSING')
              AND trigger_source_id IS NULL
            """)
    int finish(Job job, String status, UUID source);

    @Select(SELECT_JOB + """
            WHERE subject_type=#{type} AND subject_id=#{subject} AND node=#{node}
              AND generation::text=#{generation} FOR UPDATE
            """)
    Optional<Job> lockOriginal(String type, UUID subject, String node, String generation);

    // A retained event must agree with the clock. The Inbox survives Outbox retention.
    @Select("""
            SELECT EXISTS (
                SELECT FROM inbox i JOIN reminder_jobs j ON j.id=#{job.id}
                WHERE i.consumer='reminder-v1' AND i.event_id=#{source}
                  AND i.processed_at BETWEEN j.created_at AND #{createdAt}
            ) AND NOT EXISTS (
                SELECT FROM outbox WHERE event_id=#{source} AND (
                    (event_type,aggregate_type,aggregate_id,deliver_at,payload->>'node',payload->>'generation',
                     payload->>'subjectType',payload->>'subjectId')
                    IS DISTINCT FROM ('ReminderDue',#{job.subjectType},#{job.subjectId},#{job.dueAt},
                                      #{job.node},#{job.generation}::text,#{job.subjectType},#{job.subjectId}::text)
                    OR CASE WHEN pg_input_is_valid(payload->>'dueAt','timestamptz')
                            THEN (payload->>'dueAt')::timestamptz<>#{job.dueAt} ELSE true END
                    OR CASE WHEN payload->>'validUntil' IS NULL THEN #{job.validUntil}::timestamptz IS NOT NULL
                            WHEN pg_input_is_valid(payload->>'validUntil','timestamptz')
                            THEN (payload->>'validUntil')::timestamptz IS DISTINCT FROM #{job.validUntil}
                            ELSE true END
                )
            )
            """)
    boolean recorded(UUID source, Instant createdAt, Job job);
}
