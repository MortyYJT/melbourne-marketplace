# ADR-008 Reliable events: transactional outbox + inbox

Status: accepted (2026-11-30), details in TECHNICAL_DESIGN.md (M3)

- Producer writes business rows + `outbox(event_id, aggregate_type, aggregate_id,
  aggregate_version, event_type, schema_version, payload jsonb, occurred_at, correlation_id,
  status, attempts, next_attempt_at, lease_owner, lease_until)` in one transaction.
- Publisher (each instance): claim a batch with `FOR UPDATE SKIP LOCKED`, set lease, commit;
  send to RocketMQ outside the DB transaction; mark SENT by `event_id AND lease_owner`. Unknown
  send outcome ⇒ resend (at-least-once). Exponential backoff with jitter; after N attempts
  status `FAILED` (alerted, replayable by script with the same event_id).
- Consumer: insert `inbox(event_id)` + business update in one transaction; duplicate key ⇒ skip;
  apply only if `aggregate_version` is newer; ACK after commit.
- RocketMQ transactional messages are documented as the studied alternative, not implemented.
