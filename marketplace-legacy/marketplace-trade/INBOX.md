# Expiry inbox (M3-05)

`ExpiryInboxConfiguration` starts a remoting consumer only when
`MARKETPLACE_MQ_ENABLED=true`, using `ROCKETMQ_NAMESRV`. Topic is
`trade_expiration_v1`, tag `TradeExpirationCheckRequested`, consumer group
`trade-expiration-v1`. Consumption starts at the first available offset. The
consumer has one to two threads and maxReconsumeTimes=16; repeated failures then
follow RocketMQ's DLQ path. Monitor retries and `%DLQ%trade-expiration-v1`.
MQ remains off by default; the independent 60-second DB scan still runs.

V3 adds Trade's inbox(event_id, received_at). `ExpiryListener` decodes the event;
`ExpiryInbox.accept` validates it, inserts the event ID with ON CONFLICT DO NOTHING
and calls ExpiryService in the same transaction. A duplicate returns immediately.
EXPIRED/UNCHANGED commit and only then return CONSUME_SUCCESS. NOT_DUE/BUSY throw
so the marker rolls back; the listener returns RECONSUME_LATER. Invalid JSON,
invalid fields, unknown Trade and transaction failures also retry. No poison
message is marked processed silently. A lost ACK causes safe duplicate replay.

Boundary validation follows Listing's M3-04 Bean Validation pattern, matching
trade-expiration-check-requested.schema.json: required fields, UUIDv7 IDs, exact
event/aggregate/schema version, bounded integer version, UTC Z timestamps parsed
as Instants, and safe correlation ID. Like other ADR-008 consumers, it tolerates
additive fields even though the producer schema is closed. The event's correlation
ID scopes the expiry transaction, including both outgoing snapshots.

The service retains its REQUIRED propagation: inbox, Trade cancellation, authority
release and outgoing snapshots commit together. It rechecks DB time after taking
authority then Trade locks. Early or busy deliveries must retry the original
payload; neither can consume its inbox key. Paid, stale and already-resolved
triggers commit as unchanged. Broker delivery time never authorizes expiry itself.

PG tests exercise sequential/concurrent duplicates, early rollback then retry of
the same payload, busy rollback, stale/paid unchanged, validation and outbox-failure
rollback. OutboxMqIT uses a 15-second TTL and disables scans: a real accept's outbox
trigger is sent with exact dueAt, consumed by this listener, cancels the Trade and
commits the inbox. The resulting authority event restores Listing AVAILABLE v3.
The test checks cancellation is not before dueAt. It does not wait through all 16
broker retry delays to demonstrate DLQ exhaustion; that limit is configured.

Run with JDK 21 and Docker:
`./mvnw -q -pl marketplace-trade,marketplace-listing -am verify`.
