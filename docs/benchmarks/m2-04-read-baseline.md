# M2-04 read-path baseline

Captured 2026-12-02 (UTC timestamp in the [raw plans/results](m2-04-read-baseline-output.txt)).
PostgreSQL 17.12, Redis 7.4, JDK 21.0.13.1 on a local arm64 Mac/Docker setup.
PostgreSQL uses its test-image defaults: shared_buffers=128MB, work_mem=4MB;
server-lite uses a smaller buffer budget. These measurements are not production capacity estimates.

## Reproduce

With JDK 21 and Docker, from the repository root:

```sh
mvn -q -pl marketplace-listing -am -Pread-baseline verify
```

`ReadBaselineIT` creates isolated PostgreSQL/Redis containers with random host
ports, seeds 30,000 deterministic synthetic listings across 100 sellers and five
categories, then runs ANALYZE. It compares the old indexes with migration V3 by
dropping/recreating **only its disposable database's** price index. No developer
or deployed database is contacted. Full output is written to
`marketplace-listing/target/read-baseline/baseline.txt`.

60% of rows are AVAILABLE; the rest cover RESERVED/SOLD/OFFLINE/DRAFT. About 3.2%
are archived. Prices are permuted, timestamps have four-row ties, and each seller
has mixed states. Queries select the actual ListingMapper columns with bound
parameters, first-page size 20, deterministic ties, and fresh/custom plans.
Buffers are warm from insertion/ANALYZE; EXPLAIN timings below are single server
executions, separate from the repeated Java detail measurements.
Group A and B misses use the detail primary-key plan below; a hot B read has no
PostgreSQL plan because it executes no SQL.

## SQL plans

| Query | Before, ms | After, ms | After plan / index |
| --- | ---: | ---: | --- |
| Public newest | 0.011 | 0.011 | `listings_public_newest`, index scan |
| Public price ASC | 2.973 | 0.020 | `listings_public_price`, index scan |
| Public price DESC | 2.713 | 0.025 | Same index backward + incremental sort |
| Category + newest | 0.016 | 0.015 | `listings_public_newest`, filter category |
| Mine + newest | 0.010 | 0.009 | `listings_owner_newest`, index scan |
| Detail | 0.004 | 0.005 | `listings_pkey`, index scan |
| Public total count | 2.363 | 2.385 | Sequential scan |
| Category total count | 1.749 | 1.771 | Sequential scan |
| Mine total count | 0.052 | 0.053 | Owner index bitmap scan |

**One measured index addition:** V3 adds
`(status, price_cents, created_at DESC, id DESC) WHERE NOT archived`.
Price ordering previously scanned 30,000 rows, filtered to 17,420, and used a
top-N heapsort (834 shared-buffer hits). ASC now reads 20 rows with 23 buffer
accesses; DESC reads 21 rows and incrementally sorts the descending-date/id ties.
The index is 1,864 kB here and adds maintenance work on writes. Its predicate
does not require proving a parameter's membership in a status list.

No category/detail/owner index was added: those page plans already return quickly.
Exact total counts still scan many matching rows and dominate these small page
queries. Caching detail does not optimize browse counts or large offsets.

## Detail: group A versus group B

Both groups call the same anonymous visibility rules below HTTP/JWT. A uses
`ListingService.loadVisible` (the uncached DB path); B uses `get` with one hot,
public AVAILABLE key. After 200 warm-up iterations, each group runs 500 reads in
three rounds, alternating order. Each round starts with a populated five-second
cache entry. A test-only MyBatis interceptor counts detail queries; it does not
mock results. Timings include Java mapping/JSON and the client/container round trip.

| Round | Group | p50, ms | p95, ms | p99, ms | Detail SQL queries |
| --- | --- | ---: | ---: | ---: | ---: |
| 1 | A: DB | 0.184 | 0.266 | 0.398 | 500 |
| 1 | B: cache | 0.175 | 0.254 | 0.305 | 0 |
| 2 | A: DB | 0.150 | 0.186 | 0.223 | 500 |
| 2 | B: cache | 0.136 | 0.179 | 0.221 | 0 |
| 3 | A: DB | 0.133 | 0.198 | 0.370 | 500 |
| 3 | B: cache | 0.129 | 0.162 | 0.186 | 0 |

The demonstrated benefit is eliminating DB detail reads. Local latency differences
are small and drift with JVM warm-up/scheduling; this is one thin payload and one
hot key, without concurrency, stampedes or memory pressure. Hits do not refresh
TTL. Owner, hidden, RESERVED/SOLD, browse and mine paths do not use cached views.

Committed PATCH/archive and newer authority projections evict after commit.
Redis read/write/delete failures fall back to DB behavior; owner reads always
use DB visibility/data. This remains ordinary cache-aside: a racing miss refill
or failed invalidation can retain an old public snapshot until its five-second
TTL. It is never an authorization for mutations or proof of current tradability.
There are no distributed cache locks, delayed deletes or background refresh jobs.
