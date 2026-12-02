# T3: multilevel cache — interview notes

## Design and entry points

Listing's public AVAILABLE detail is a derived read path. Owners, hidden views and
key writes use PostgreSQL; Redis never grants tradability. Two independent caches
can return different revisions temporarily, so a local mutex alone is insufficient.

[ListingDetailCache](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/ListingDetailCache.java)
coordinates Caffeine, shared futures, the rebuild mutex and pub/sub.
[ListingCacheStore](../../marketplace-listing/src/main/java/com/melbournemarketplace/listing/ListingCacheStore.java)
executes the [Lua scripts](../../marketplace-listing/src/main/resources/cache/).
[V5](../../marketplace-listing/src/main/resources/db/migration/V5__listing_read_version.sql)
increments one internal revision for metadata and Trade projection changes.
PATCH/archive, PublicationClaims and TradabilityInbox register invalidation with
that committed revision. Public JSON/domain versions remain unchanged.

Read chain: L1 -> L2 -> best-effort per-ID lock -> begin token/Redis time -> fresh
DB statement -> conditional L2 fill -> identity-checked L1 installation. A mutex
loser rechecks L2 once and never begins/fills. Owners bypass retained views.

## Principles and alternatives

- L1 is bounded to 1,000 entries and 1 s; L2 payload expiry is 4–5 s from begin,
  never renewed by hits. L1 cannot extend the source payload's remaining lifetime.
- A key deletion loses the version floor. A floor alone can be LRU-evicted.
  Fill requires the original token still to exist, a nondecreasing revision and
  Redis elapsed time below 2 s. Missing state rejects; it never authorizes refill.
- Every begin rotates its token, so another load cannot renew an older load's
  budget. Local completion also needs the original placeholder to remain present.
- After commit, invalidate locally and raise the Redis floor. Publish on equality
  too: L2 may already contain v2 while another L1 still contains v1.
- Each instance receives pub/sub. Competing MQ consumption would notify only one
  instance. Pub/sub is lossy, so expiry supplies recovery; reconnect clears L1.
- Subscription registration is async and throttled. Without a ready subscription,
  reads use L2/DB and completed entries are not retained in L1. Availability must
  not wait behind a subscription monitor during a Redis pause.
- Single-flight reduces same-process duplication; Redisson reduces cross-instance
  rebuilds. LRU/lease expiry can defeat that mutex, so it is an optimization, not
  a correctness lock. Logical expiry reduces waiting by serving stale data; the
  retained public-view policy instead uses bounded hard expiry.
- Negative entries are L1-only and brief. L2 placement can share repeated misses,
  but random IDs add Redis keys/operations. A Bloom filter adds initialization and
  false-negative risks; it was not needed for this retained path.

## Measured evidence and limits

See [T3 results and raw traces](../experiments/t3-cache.md). A–D are test-only
ablations; E is unchanged production code. The run uses two application contexts
in one JVM, not two independent processes. Calls enter services rather than HTTP.
Eight clients are paced below a 200 reads/s ceiling while a fixture writer targets
10 updates/s. This proves specific coherence/fallback behaviour at that scale;
it is not a maximum-throughput or shared-server performance result.

The held-read experiment distinguishes cache backfill from an old in-flight DB
snapshot. A response-order regression from a read already started before commit
is permitted by ADR-010, even for plain SQL. New requests seeing retained old data
beyond the bound are a different failure. The report retains both counters and
states the literal criterion's limitation instead of calling every case “zero stale”.

The formal 60-case run recorded 104,259 reads and 5,762 committed fixture writes.
E's baseline combined cache hit fractions were 85.9% uniform / 90.6% Zipf, below
95%. Its Zipf P99 (5.600–5.828 ms) exceeded direct PG (2.331–2.444 ms) at this
capped load. The benefit shown is a fenced stale backfill, not a universal speedup.
E had no post-start regression beyond 7 s; its worst sampled post-start stale
window was 2,908 ms with Redis paused. Two held pre-commit E requests completed
up to 8,016 ms stale after newer replies: literal completion monotonicity was not
satisfied, consistently with ADR-010's in-flight exception. All 20 Listing
PATCH/archive guard probes used DB state and rejected RESERVED rows.

The bounded logical-expiry microcomparison returned 20/20 stale values quickly
while rebuilding; the mutex returned 0/20 stale and waited. Its added 50 ms
rebuild delay is synthetic. L2 negative sharing saved one repeated-miss SELECT,
but random misses added 400 Redis commands / 200 retained keys for 200 requests.
No production policy was changed based on these small comparisons.

## Likely interview questions

1. **Why not use DEL after commit?** A pre-commit reader can refill after that DEL.
   The token/floor protocol rejects it, including when a watermark was evicted.
2. **Why one read_version?** Content and Trade versions advance independently;
   neither their max nor updatedAt orders the complete Listing snapshot.
3. **Why does L1 need identity checks?** An async load can finish after invalidation.
   Removing its placeholder must prevent it from reinstalling stale data.
4. **Why use Redis TIME?** A client clock or a later begin must not extend an old
   load's budget. Redis stores begunAt and enforces elapsed time atomically.
5. **Why publish equal versions?** A reader can fill the new version before the
   writer's afterCommit; remote L1 holders still need the signal.
6. **What happens when Redis fails?** Requests fall through to SQL. No completed
   L1 installation while subscription is unavailable, no application retry loop.
7. **Does the mutex ensure correctness?** No. It can expire/be evicted. DB authority
   and conditional fill/identity checks remain necessary.
8. **Why not serve logically expired data?** It trades latency for stale replies.
   The supplementary model makes that cost explicit; it is not retained by default.
9. **Is the 7 s bound strict response-order monotonicity?** No. It bounds cache-added
   staleness and excludes an already-started DB snapshot, as the raw traces show.
10. **Can these numbers go on a resume as QPS improvement?** No. No QPS or latency
    improvement was measured: pacing capped reads/s for every group and E's P99 was worse
    than A's. The evidence is correctness: fenced stale backfill, bounded fault windows
    and DB-guarded key writes, at a capped closed-loop load.
