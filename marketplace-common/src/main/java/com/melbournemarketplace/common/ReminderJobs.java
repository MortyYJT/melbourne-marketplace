package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ReminderJobs {
    record Job(UUID id, String subjectType, UUID subjectId, String node, long generation, Instant dueAt,
               Instant validUntil, String status, Instant nextAttemptAt, Instant leaseUntil) {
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

    String SELECT_JOB = """
            SELECT id,subject_type,subject_id,node,generation,due_at,valid_until,status,next_attempt_at,lease_until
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
            UPDATE reminder_jobs SET status=#{status},next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL
            WHERE id=#{job.id} AND status=#{job.status} AND status IN ('PENDING','FAILED','PROCESSING')
            """)
    int finish(Job job, String status);
}
