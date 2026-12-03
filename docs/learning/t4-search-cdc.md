# T4: search read models and CDC — interview notes

## Entry chain and evidence

The query path is [SearchQuery](../../marketplace-search/src/main/java/com/melbournemarketplace/search/SearchQuery.java)
→ [PgBaseline](../../marketplace-search/src/main/java/com/melbournemarketplace/search/PgBaseline.java)
(read-only SQL, FTS/GIN and centroid distance), or
[ElasticsearchSearch](../../marketplace-search/src/main/java/com/melbournemarketplace/search/ElasticsearchSearch.java)
(PIT, full text/filters, geo, search_after). These are the real methods measured by
[T4Experiment](../../marketplace-search/src/test/java/com/melbournemarketplace/search/T4Experiment.java),
with a test-only pooled PG connection source. HTTP/JWT/gateway costs are excluded.
See the [report and committed raw results](../experiments/t4-search.md).

Write chain: Listing transaction → V5 read_version trigger → WAL/FULL row image →
pgoutput/Debezium → [CdcBatchConsumer](../../marketplace-search/src/main/java/com/melbournemarketplace/search/CdcBatchConsumer.java)
→ [CdcBulkWriter](../../marketplace-search/src/main/java/com/melbournemarketplace/search/CdcBulkWriter.java)
→ per-item durable result → markProcessed/markBatchFinished → file-offset flush and
slot feedback. Separately, refresh makes the revision visible to alias queries.
[CdcSnapshotMapper](../../marketplace-search/src/main/java/com/melbournemarketplace/search/CdcSnapshotMapper.java)
uses the committed complete image and pinned suburb centroids, never a later SQL
fetch that could mix revisions. Search is never the tradability authority.

## Principles and trade-offs

- A GIN expression index makes token lookup available; it does not force the
  planner to use GIN. With LIMIT/order and selective predicates, a partial B-tree
  plus filtering/incremental sort can be cheaper. Read EXPLAIN/BUFFERS instead of
  calling every indexed SQL path an index scan of the same kind.
- PostgreSQL English FTS and ES English/BM25 are different retrieval/ranking
  systems. A fair head-to-head needs identical data, filters and a comparable sort.
  This experiment uses NEWEST/DISTANCE and checks IDs/order, not equal rank scores.
- Geo queries here use area centroids. They measure approximate suburb distance,
  exclude unknown centroids and do not reveal a seller's precise position.
  PostgreSQL computes the baseline distance; PostGIS is not measured.
- PIT freezes an index view; search_after avoids deep offsets; explicit ID breaks
  score/time/distance ties. PG keysets on static fixtures are comparable for this
  experiment, but do not gain cross-page PIT isolation under concurrent writes.
- read_version fences one Listing row across metadata and Trade projection changes.
  LSN is a stream checkpoint, not an aggregate revision. Neither timestamps nor
  max(contentVersion, tradabilityVersion) provides the same ordering guarantee.
- FULL replica identity keeps unchanged TOAST fields available. A placeholder is
  a visible failure, not permission to fetch a newer description and mix versions.
- Bulk HTTP success can contain failed items. All items/chunks must be durable or
  strictly superseded before the callback advances an offset. An unknown network
  outcome replays the same ID/version; external_gte would weaken equal-version
  protection.
- An archive is a retained nonvisible tombstone. ES DELETE's temporary version
  memory cannot protect against an arbitrarily late old visible snapshot.
- A slot protects recoverability by retaining WAL, but can consume disk. A WAL cap
  can invalidate it; a missing/invalid slot or offset needs a fresh generation,
  not a fabricated resume LSN. REPLICATION is broader than normal SQL SELECT grants.
- Rebuild uses a new slot/index/offset identity and a consistent initial snapshot.
  A captured heartbeat proves catch-up through W1 even when Listing is idle.
  Before the write pause, wait for source checkpoint flush; under the SHARE lock,
  sink ACK plus reconciliation is sufficient. Version-fenced replay makes another
  flush wait under the lock unnecessary. Alias swap is atomic; the old generation
  remains until deliberate retirement.
- Synthetic attribute/date correlation can affect plan choice and filter cost.
  The cyclic fixture is one reproducible workload, not a uniform or production
  data distribution; another distribution or PG index/vector design needs its own run.
- Prepared statements change plans. pgjdbc server-prepares a statement after five
  executions; PostgreSQL then tries five custom plans and may keep a cached
  generic plan. That plan ignores parameter selectivity and can be ten times
  slower (here 114 ms vs 11 ms for filters and 2.27 s vs 0.31 s for geo at 1M). EXPLAIN the generic plan as well as the
  custom one, and check pg_prepared_statements' generic_plans/custom_plans.
- A CFS CPU quota is not the same as having that many CPUs. A two-CPU quota lets
  bursts run on more CPUs, then throttles the whole cgroup until the 100 ms
  period ends, which can create a tail cluster that sets P95. Read cpu.stat
  nr_throttled/throttled_usec, or pin with cpusets, before explaining a tail.
- Parallel query workers allocate dynamic shared memory in /dev/shm. Docker's
  64 MiB default produced "could not resize shared memory segment" errors at 1M
  rows with eight concurrent clients.
- Quantiles depend on samples and workload. Fixed-concurrency closed-loop clients
  reduce arrival rate as service slows; their latency does not establish an
  open-loop arrival SLO. Warm 20-second runs and sampled RSS/PSS do not establish
  production capacity. RSS double-counts shared mappings; PSS is more informative
  for PG's process model. ES adds memory/storage alongside the source database.

## What the measured evidence says

The formal run reached 1M rows inside the local caps. ES's mixed-load P95 stayed
between 10 and 26 ms at every scale. PG's P95 was 14 ms at 10k (comparable to
ES), 105 ms at 100k and 1.85 s at 1M. The 1M PG number is saturated closed-loop
latency: eight clients on two pinned CPUs and a 768 MiB container. Per query,
the custom plans cost 7 ms (text), 11 ms (filters) and 314 ms (geo). The
generic plans PostgreSQL cached after pgjdbc's server-side prepare cost 114 ms
(filters) and 2.27 s (geo), and the single-client loop ran on those. The geo
bitmap heap scan reads about 62k 8-KiB heap blocks (~0.48 GiB) per execution from
outside shared buffers, because the 828 MiB of table and indexes does not fit the page
cache under the 768 MiB container cap (128 MiB shared_buffers). ES also had more memory (1.25 GiB versus
768 MiB) and about a GiB more process memory, so PG's absolute numbers depend
on that budget. The source/index data matched and all six 10k fault cases
recovered cleanly.

Visibility P95 was about a second even though ES query P95 was well under
100 ms. That is the main distinction I would demonstrate in an interview: query
execution, sink durability, refresh visibility and durable source checkpoints
are different clocks. The first report's tail cluster also taught a measurement
lesson. Pinning CPUs and reading cpu.stat replaced a guessed explanation
(JIT/merge) with recorded evidence, and the cross-run change is still stated as
uncontrolled.

## Interview questions

1. **How did you avoid an unindexed SQL strawman, and why was PG slow at 1M?** I
   called the existing PG query implementation, applied the real migrations and
   FTS/GIN setup, used pooled connections and EXPLAINed PgBaseline's exact SQL as
   custom, generic and serial plans. The 1.85 s P95 is queueing plus plan
   choice: the custom plans cost 7–314 ms, but the plan cache sometimes kept
   generic plans that were 7–10 times slower, and the 828 MiB of table and indexes
   does not fit the page cache under a 768 MiB container, so each geo query reads
   ~0.48 GiB of heap from outside shared buffers. I would not claim PG "cannot" do 1M; I would say this budget
   and plan cache could not, and name what to change (memory, plan_cache_mode or
   a stored tsvector/PostGIS design) for a separate run.
2. **Why not compare relevance scores?** PG ts_rank_cd and Lucene BM25 use different
   statistics/formulas. I used the same controlled English terms and NEWEST or
   DISTANCE sorts, then checked result IDs/order and complete source/index equality.
3. **Why can a 10 ms query return old data?** Query duration and commit-to-visible
   latency are different. CDC must process the commit, ES must acknowledge it, and
   refresh must expose it. I measured a separate commit-timestamp-to-alias-visible
   distribution, including polling uncertainty.
4. **What proves safe recovery after a crash?** The child JVM is killed after an ES
   write but before ACK. Restart replays that revision as an external-version conflict
   and reconciliation returns zero differences. The offset file is not required to stay
   byte-identical: it legitimately changes while an engine runs (heartbeat control records
   about every 10 s, always positions before any bad record). The invariant is that the
   stored offset never passes an unacknowledged record, shown by restarting and hitting
   that record again.
5. **What happens on partial Bulk failure?** A transient item failure holds the
   callback offset. Replaying a chunk can repeat successful items; their equal
   versions are superseded. A mapping error halts instead of DLQ-and-advance.
6. **How do you prevent archive resurrection?** Keep a nonvisible tombstone at the
   committed read_version and reject an older visible snapshot through strict
   external versioning. The T4 archive fault checks the fields after late replay.
7. **Why does a heartbeat help cutover?** It produces a captured record beyond W1.
   Observing ordered ACK/flush proves catch-up even with no Listing changes; the
   final write pause/reconciliation checks the actual candidate documents.
8. **Is a clean reconciliation during writes a permanent guarantee?** No. Separate
   PG and ES snapshots can straddle commits/lag. The cutover comparison pauses
   Listing writes, while on-demand mismatches during active traffic are diagnostic.
9. **Does SELECT-only mean the CDC account is isolated to those rows?** No.
   REPLICATION can decode all changes in its connected database and manage cluster
   slots. The publication/table filter is a capture setting, not a security boundary.
10. **What does P99 mean with 60 visibility samples?** Nearest-rank P99 is the maximum
    observation. I retain raw samples and clock/polling information and do not
    present that as a stable production-tail estimate.
11. **What was not tested?** Cold cache, random arrival/open-loop capacity, HTTP/TLS,
    PostGIS, equivalent relevance ranking, PG with ES's memory budget, larger-scale
    fault recovery, prolonged outages/failover and shared-server performance. The report records actual 1M query completion; fault recovery remains
    measured at 10k, without inventing larger-scale fault results.
