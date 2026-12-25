# Tradability inbox (M3-04)

`InboxConfiguration` subscribes to `trade_listing_tradability_v1` with tag
`ListingTradabilityChanged`, group `listing-tradability-v1`, when
`MARKETPLACE_MQ_ENABLED=true`. `ROCKETMQ_NAMESRV` selects the private NameServer;
workers remain disabled by default pending broker deployment approval.

The remoting listener decodes a version-1 full snapshot, tolerating additive JSON
fields. `TradabilityInbox.accept` validates the boundary, inserts inbox(event_id)
with ON CONFLICT DO NOTHING, checks existing listing ownership, and calls the
existing PublicationMapper version-guarded projection in one transaction. Older
versions cannot overwrite newer ones. Archived listings still project; no metadata
row is created from an event. Unknown listing/schema/owner rolls back and retries.

On an actual projection change, ListingDetailCache.evictAfterCommit registers the
hook with the committed internal read_version; a rollback cannot invalidate an
uncommitted state. The trigger increments that revision even for projection-only
changes, and the hook publishes the versioned L1/L2 invalidation after commit.
Cache invalidation failure retains the existing short-TTL fallback. The listener ACKs only after the
transactional method returns; failures return RECONSUME_LATER and are logged.
Monitor the broker retry/DLQ for poison events rather than silently discarding them.

V4 adds the inbox table. PostgreSQL/Redis tests cover duplicate IDs, reordered
versions, post-commit eviction and rollback. OutboxMqIT in Trade verifies the real
Trade outbox -> RocketMQ -> Listing process -> projection/inbox path.
