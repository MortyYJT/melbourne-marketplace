# Transactional outbox publisher (M3-04)

Business commands already insert immutable events into V2's outbox in their own
transaction. This component never changes those commands or their payloads.
`OutboxConfiguration` creates a RocketMQ Spring 2.3.6 template and schedules
`OutboxPublisher.poll` when `MARKETPLACE_MQ_ENABLED=true` (default false until
broker deployment is approved). Set `ROCKETMQ_NAMESRV` to the private NameServer,
e.g. `localhost:9876` for infrastructure/compose.yaml, or `rocketmq-namesrv:9876`
inside server-lite. No Proxy/gRPC client is used.

Before enabling producer/consumer, create topics `trade_listing_tradability_v1`,
`trade_lifecycle_v1`, `trade_expiration_v1` on the broker (one queue each is enough
for the demo). Tags are eventType; message keys are eventId. The broker needs
`timerWheelEnable=true`. Expiry checks use `syncSendDeliverTimeMills` with the
payload's original dueAt, never delay levels. Existing expiry contract prose still
says “delay level”; the task's exact-timestamp requirement and the proven M0-03
API are followed here. No outbox deliver-at column is added.

Each poll claims up to ten due PENDING or expired SENDING rows using
FOR UPDATE SKIP LOCKED and a fresh 60-second lease token, then commits. Sends run
outside that transaction. Marking SENT or scheduling a retry is fenced by eventId
and lease_owner. Failures back off exponentially with jitter (initial 1–2 seconds,
up to 256–512 seconds); attempt ten becomes FAILED with an error log containing
eventId. Inspect FAILED rows/logs and broker DLQs; there is no alerting integration
in this milestone. `scripts/replay-outbox.sql` requeues one explicitly chosen FAILED
row without changing its eventId or payload. A crashed holder's lease expires;
a lost send/ACK or database outcome can duplicate delivery. Inbox dedupe is required.

No FIFO assumption: full snapshots and aggregate versions tolerate reordering.
Lifecycle and expiry events can share a Trade version, so eventId is the transport
identity. The expiry consumer/DB sweep belongs to M3-05, not this publisher.

Verification: `JAVA_HOME` pointing to JDK 21, then
`./mvnw -q -pl marketplace-trade,marketplace-listing -am verify`.
`OutboxPublisherTests` uses PostgreSQL; `RocketOutboxSenderTests` checks exact dueAt
and key mapping. `OutboxMqIT` uses isolated RocketMQ 5.3.2 containers on remoting
ports 19876/11911/11909 (not dev core's ports), plus real PostgreSQL/Redis and a
packaged Listing process, exercising broker failure/restart through projection.
The ports must be free; these tests require Docker and do not silently skip.

Deployment proposal and measured limits: `deploy/rocketmq-footprint.md`.
Shipping scripts are unchanged; enabling the profile does not enable application
workers automatically. Activation/broker configuration packaging is a later lead decision.
