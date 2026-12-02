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
- Quantiles depend on samples and workload. Fixed-concurrency closed-loop clients
  reduce arrival rate as service slows; their latency does not establish an
  open-loop arrival SLO. Warm 20-second runs and sampled RSS/PSS do not establish
  production capacity. RSS double-counts shared mappings; PSS is more informative
  for PG's process model. ES adds memory/storage alongside the source database.

## What the measured evidence says

The formal run reached 1M rows inside the local caps. At that scale the mixed
P95 was about 59 ms for ES and 1,914 ms for this PG baseline, while the 10k
selective filter favored PG (about 2 ms versus 53 ms). ES therefore did not win
every query shape; it also added about a GiB of process memory alongside PG.
The source/index data matched and all six 10k fault cases recovered cleanly.

Visibility P95 was about a second despite sub-100 ms ES query P95. That is the
main distinction I would demonstrate in an interview: query execution, sink
durability, refresh visibility and durable source checkpoints are different clocks.
The report retains individual samples, sparse resource observations and explicit
limits; it does not turn one cyclic synthetic workload into a production promise.

## Interview questions

1. **How did you avoid an unindexed SQL strawman?** I called the existing PG query
   implementation, applied the real migrations and FTS/GIN setup, used pooled
   connections and retained index definitions plus EXPLAIN/BUFFERS evidence. I did
   not force the planner away from sequential or B-tree plans.
2. **Why not compare relevance scores?** PG ts_rank_cd and Lucene BM25 use different
   statistics/formulas. I used the same controlled English terms and NEWEST or
   DISTANCE sorts, then checked result IDs/order and complete source/index equality.
3. **Why can a 10 ms query return old data?** Query duration and commit-to-visible
   latency are different. CDC must process the commit, ES must acknowledge it, and
   refresh must expose it. I measured a separate commit-timestamp-to-alias-visible
   distribution, including polling uncertainty.
4. **What proves safe recovery after a crash?** The child JVM is killed after an ES
   write but before ACK; offset bytes stay unchanged. Restart replays that revision
   as an external-version conflict and reconciliation returns zero differences.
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
    PostGIS, equivalent relevance ranking, larger-scale fault recovery, prolonged
    outages/failover and shared-server performance. The report records actual 1M query completion; fault recovery remains
    measured at 10k, without inventing larger-scale fault results.
