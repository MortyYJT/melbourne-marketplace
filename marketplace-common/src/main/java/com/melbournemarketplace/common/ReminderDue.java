package com.melbournemarketplace.common;

import java.time.Instant;
import java.util.UUID;

/** The source event ID and the validated ReminderDue payload, independent of broker metadata. */
public record ReminderDue(UUID eventId, String subjectType, UUID subjectId, String node, long generation,
                          Instant dueAt, Instant validUntil) {}
