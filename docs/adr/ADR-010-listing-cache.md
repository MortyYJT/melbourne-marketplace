# ADR-010 Listing detail: Caffeine L1 and version-fenced Redis L2

Status: accepted (2026-12-02, lead review after M4-00), PRD T3, D06

## Context

M2-04 caches only an anonymous/nonowner public detail of an AVAILABLE, nonarchived
listing, for five seconds in Redis. `ListingDetailCache.evictAfterCommit` deletes
the key. A read that began before a write can subsequently refill that deleted key.
Each future Listing instance also needs its own L1 invalidation. Cache correctness
must tolerate the existing disposable `cache-redis` (8 MiB, `allkeys-lru`); it must
never use the authentication denylist Redis.

## Decision

### One revision for the entire row

M4-01 adds `listings.read_version bigint NOT NULL DEFAULT 1`, with a PostgreSQL
BEFORE UPDATE trigger setting `NEW.read_version = OLD.read_version + 1`. Every row
update, including a synchronous or inbox Trade projection, advances it in the same
transaction. Existing rows start at 1; row locks serialize increments. Keep the
existing content/tradability versions and public API unchanged. Neither their max
nor `updated_at` orders both kinds of change. This internal revision is also the
search snapshot version in ADR-011. Use the existing safe integer ceiling
9,007,199,254,740,991 so Redis Lua numeric comparisons remain exact.

### Reads, expiry and stale fills

- Caffeine L1: maximum 1,000 entries per instance; expire after write in **one
  second**, further limited by the originating L2 payload's remaining lifetime.
  No sliding expiry. Only public AVAILABLE views enter either cache; owners and
  other states read PostgreSQL. Retain caller-dependent HTTP `Cache-Control:
  no-store`; this internal cache does not authorize shared HTTP caching.
- L2 key `listing:public-detail:v2:{listingId}` is one hash containing `version`,
  random `token`, Redis `begunAt`, optional `payload`, and `expiresAt`. Payload TTL
  is **4–5 seconds** (subtract random jitter), never renewed by a hit. Expired payloads are misses,
  even while the hash exists. The hash/fence expires **60 seconds** after begin,
  fill or invalidation. LRU can evict it sooner; correctness must not depend on retention.
- Before a DB load, an atomic begin script reads Redis TIME, stores `begunAt`
  and a fresh UUID load token, and returns that token and Redis time. Preserve the
  existing version floor, or initialize it to 0 if absent. Each begin rotates the
  token so a later load cannot reset an older load's budget.
- The DB read is a fresh statement snapshot taken **after begin returns**, with
  no enclosing REPEATABLE READ or wider transaction opened earlier. Retain the
  returned token and the row's `read_version`.
- A fill script succeeds only if the hash still exists, its token equals the
  captured token, its version is <= the candidate version, and Redis TIME minus
  the stored `begunAt` is **less than 2,000 ms**. Clamp `expiresAt` to
  `min(requestedExpiry, redisNow + 5000)` and reject an already-expired result.
  Update version/payload/absolute payload expiry atomically. A missing hash is
  **rejection**, never permission to create it during fill. A rejected fill does not populate L1 either.
- Use Redis TIME for L2 absolute deadlines; use elapsed monotonic time locally.
  Carry the L2 remaining lifetime into L1, subtracting time spent fetching it.
  A payload cannot gain another five seconds when copied between tiers. The PoC
  verifies the server-side deadline and clamp even with a far-future requested expiry.
- A DB result exceeding the two-second load budget may answer the original read
  but is not cached. Set the corresponding query/load timeout in M4-01. A load
  cannot sit paused for 60 seconds and later recreate an expired watermark.
- Per-key L1 single-flight keeps a placeholder/future. Invalidation removes that
  placeholder; completion installs only if it is still the identical placeholder
  and within its original deadline. Eviction/re-creation must fail that identity
  check too. Do not use a loader that unconditionally puts on completion.

After commit, remove the writer's L1 entry/in-flight placeholder immediately. Run
one Redis script that raises the floor to the committed revision, rotates the
UUID token, removes payload and sets the 60-second fence TTL, **only if the incoming
revision is greater**. Independently, whenever the incoming revision is **greater
than or equal to** the stored floor, publish `{listingId, readVersion}` on
`listing-detail-invalidated-v1` in the same script. A reader may already have filled
that revision before afterCommit; equality must still notify other L1 holders.
L1 removal is idempotent. Old/duplicate invalidations cannot reduce the floor or
delete a newer payload. All paths that change the row
(metadata, archive, synchronous projection and inbox projection) invoke this hook.
There is no new outbox for cache notifications: TTL is the recovery guarantee.

A pure `DEL` loses the floor. A pure version CAS also fails if its watermark is
LRU-evicted. Token equality plus rejection on missing state closes both holes:
old read → invalidate/evict → fresh begin has a new token → old fill loses.
A fence reclaimed after 60 seconds has the same rule. This does not promise that
an old snapshot is never served when the invalidation itself was lost.

### Every instance and failure behaviour

Use a Redis pub/sub subscription **on every Listing instance**, not a shared
RocketMQ competing consumer. Each received message invalidates that instance's
L1 entry and placeholder. Redis publishes to every connected subscriber, but
[pub/sub is at-most-once](https://redis.io/docs/latest/develop/pubsub/): disconnected
instances miss messages. One-second L1 expiry and inherited L2 expiry supply the
bound; pub/sub supplies the fast path. Clear L1 on subscription reconnect, then
resume. Startup has an empty L1; no per-instance durable subscription is needed.

| Situation | Behaviour / stated bound |
|---|---|
| Healthy invalidation | Local L1 removed after commit; incoming >= stored publishes, including when a reader filled the committed revision first. Other instances remove L1 on delivery. Only incoming > stored rotates the token/removes payload; the version floor rejects older fills even in the equality case. No latency SLO claimed yet. |
| Subscriber misses message | Its L1 expires within 1 s; it then uses L2, whose absolute payload expiry is preserved. |
| Writer crashes after commit, notification lost, or Redis unavailable for invalidation | A pre-commit DB load can finish within 2 s and populate a payload lasting at most 5 s. Conservatively **at most 7 s from Listing DB commit** for cache-added staleness. L1 cannot extend it. |
| Redis get/begin/fill failure | Use the DB; after a failed get/begin skip Redis put as well. Existing L1 entries retain their expiry; never serve beyond it. No retry loop or circuit breaker. |
| Redis restart, LRU eviction or fence TTL expiry | Missing token rejects any old fill. A new load begins with a fresh token. Empty L1 on JVM restart; reconnect clears an existing L1. |

The seven-second bound assumes bounded loads and no renewal of payload age; it is
an implementation acceptance requirement for M4-01/02, **not a measured M4-00
result**. It starts at the Listing commit, not at a Trade commit: upstream
outbox/projection delay is separate and can be unbounded during an outage.
Already-started reads may return their earlier DB snapshot. Trade eligibility,
reservation and payment always use the existing authoritative transactions.

### Hot keys and missing IDs

Use L1 single-flight first. For cross-instance misses, select a Redisson per-ID
mutex on cache-redis: wait at most 100 ms, fixed lease 3 s, recheck L2 after taking
it, DB load budget 2 s. A loser rechecks L2 once, then reads DB without populating
cache. Release only an owned lock. Redis lock failure also falls through to DB.
Mutex losers and lock-failure paths never call begin or fill: a stray begin rotates
the winner's token and wastes its fill.
This mutex limits work; it is not a correctness lock, and LRU/lease expiry can
allow duplicate loads. The fill fence still decides which result can be cached.

Do not serve logically expired AVAILABLE data while asynchronously rebuilding:
that complicates the declared hidden/unpublished-view window. M4-02 compares the
mutex against a bounded logical-expiry experiment before retaining extra logic.
Use an L1-only 250 ms negative entry for anonymous/nonowner NOT_FOUND, with the
same capacity limit; owner reads bypass it. IDs are server-generated, and random-ID
misses would flood the 8 MiB allkeys-lru cache-redis. M4-02 includes **L2 negative
entries** as a comparison, making this departure from PRD T3's L2 null caching
explicit. No Bloom filter in the retained path; if benchmarked as a contrast it
must never exclude uninitialized/new IDs.

## Evidence and implementation boundary

[Standalone PoC and real output](../experiments/m4-00-poc/README.md): real Redis
7.4.12 rejects fills after invalidation, lower versions, missing fences,
eviction/re-creation (ABA), and expired Redis load deadlines; it clamps requested
expiry and confirms that an equal-version invalidation publishes without deleting
the current payload/token. Unconditional fill and missing publication were each
observed failing their regressions first. The Lua files are protocol demonstrations,
not production wiring; L1 single-flight and two-instance staleness faults remain
M4-01/02 acceptance work. Caffeine version selection remains the
existing Boot BOM when M4-01 adds the dependency; no application dependencies or
deployment settings change here.

## Decisions for lead review

1. Add one DB-triggered internal `read_version` shared by cache and search; preserve
   the two existing public/domain versions.
2. Adopt the token + version Lua fence, including rejection on missing/evicted
   state, 60 s fence TTL and 2 s fill budget on the existing disposable cache Redis.
3. Choose per-instance Redis pub/sub plus bounded expiry rather than MQ broadcast;
   accept a conservative 7 s cache-added stale window from a Listing commit,
   with L1 1 s and L2 4–5 s, and no stale serving beyond expiry.
4. Start with single-flight and a best-effort Redisson rebuild mutex; keep logical
   expiry and Bloom filters as comparisons, not mandatory production machinery.
