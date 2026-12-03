# T4: local PostgreSQL / Elasticsearch and CDC experiments

## Observed results

**Largest completed scale: 1,000,000 rows.** The formal opt-in run passed in
13:52 with no query errors, no observed container OOM kills and zero full-data
ID/version/field differences before each scale's queries. All six CDC recovery
checks at 10k also reached zero differences. Owned containers were stopped.
[Run summary](results/t4-search/run-summary.txt),
[source hashes](results/t4-search/source-manifest.json) and
[all generated tables](results/t4-search/tables.md) preserve the evidence.

Mixed closed-loop load (8 clients, three cases round-robin, 20 s, warm caches):

| Rows | Run | Samples | P50 ms | P90 ms | P95 ms | P99 ms | Achieved reads/s | Errors |
|---:|---|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | es | 14,272 | 10.08 | 18.18 | 21.44 | 31.25 | 713.5 | 0 |
| 10,000 | pg | 18,541 | 7.45 | 14.93 | 18.21 | 25.19 | 926.7 | 0 |
| 100,000 | es | 21,879 | 6.82 | 10.72 | 12.23 | 16.01 | 1093.6 | 0 |
| 100,000 | pg | 3,845 | 24.27 | 104.99 | 116.16 | 133.12 | 191.8 | 0 |
| 1,000,000 | es | 9,680 | 14.31 | 29.47 | 33.67 | 42.48 | 483.6 | 0 |
| 1,000,000 | pg | 240 | 209.69 | 1586.47 | 1755.51 | 2595.90 | 11.3 | 0 |

ES met the candidate **100 ms mixed-query P95** at all three load points. PG met
it at 10k, missed it at 100k (its geo-distance case dominates) and missed it by
an order of magnitude at 1M. At 10k the two engines were comparable: PG's P95
was 3 ms lower under load, and single-client medians differed by about 1 ms.
That is not a meaningful PG win.

**The 1M PG figure is saturated closed-loop latency, not per-query cost.** Under
the same data, single-client per-case medians were:

| Rows | Query | PG single-client P50 ms | ES single-client P50 ms | PG P50 under 8 clients ms |
|---:|---|---:|---:|---:|
| 1,000,000 | text-newest | 7.90 | 3.18 | 46.21 |
| 1,000,000 | filters-newest | 102.57 | 3.45 | 209.69 |
| 1,000,000 | geo-distance | 315.43 | 10.19 | 1437.83 |

Eight clients shared two pinned CPUs and a 768 MiB container. Little's law fits
the measurement: 8 clients / 11.3 req/s ≈ 0.71 s mean residence. The query
mix's heavy cases queue behind each other. Two causes dominate, both shown in
the committed [EXPLAIN (ANALYZE, BUFFERS) plans](results/t4-search/pg-plan-1000000.json)
of PgBaseline's exact SQL and parameters:

- **Heap I/O beyond the memory cap.** geo-distance (≈156k matching rows across
  the six pinned centroids) reads about 62k 8-KiB heap blocks (~0.48 GiB) per
  execution in every plan variant; none are shared-buffer hits after warmup.
  Listing's table plus indexes is 828 MiB against a 768 MiB container cap with
  128 MiB shared_buffers, so the page cache cannot hold it. During the PG 1M run
  the PG container's cumulative block reads grew by about 1.8–2.0 GB per 5 s
  resource sample ([resources.jsonl](results/t4-search/resources.jsonl)).
- **Generic-plan regressions.** pgjdbc switches a statement to a server-side
  prepared statement after five executions (prepareThreshold=5); PostgreSQL then
  runs five custom plans and may choose the cached generic plan. At 1M,
  filters-newest's custom plan uses the partial newest B-tree with all buffer hits
  (11.7 ms), while its generic plan uses a GIN + price BitmapAnd that reads 29.7k
  blocks (118.5 ms). The single-client median of 102.6 ms matches the generic
  plan. geo-distance's generic plan took 2.78 s versus 0.55 s custom.
  text-newest stayed custom in every run. pg_prepared_statements recorded 25
  generic and 32 custom executions for filters-newest, and 17 generic and 40
  custom for geo-distance, in the 8-client 1M run. Those counts cover only
  server-prepared executions; each connection's first five unnamed executions
  are not included.

| Rows | Query | Custom ms | Generic ms | Custom, no parallel workers ms | Workers launched (custom) |
|---:|---|---:|---:|---:|---:|
| 1,000,000 | text-newest | 7.17 | 456.84 | 7.84 | 0 |
| 1,000,000 | filters-newest | 11.68 | 118.51 | 12.25 | 0 |
| 1,000,000 | geo-distance | 550.67 | 2775.93 | 421.74 | 2 |

EXPLAIN ANALYZE timings include per-node instrumentation overhead and come from
one warm execution each (after one discarded execution). They show plan shape
and buffer traffic, not a latency distribution.

**Disabling parallel workers did not help at 1M.** A third run per scale
(`pg-serial`) set max_parallel_workers_per_gather=0 for the baseline role. At 1M
its mixed P95 was 5.59 s with only 96 samples (4.6 req/s); geo-distance's P50 rose to
5.35 s while PG used only 124% CPU. Without workers, geo's heap scan has
less I/O concurrency and becomes even more I/O-bound. At 10k/100k serial and
parallel runs were within a few milliseconds of each other.

Per-query and single-client tables for every scale are in
[tables.md](results/t4-search/tables.md). PG's 1M run has 240 samples (80 per
case), so its per-case P99 is close to the maximum.

### CPU accounting and the earlier tail cluster

The first formal run (commit 0db7f6a) used a two-CPU CFS quota per container.
In that run, 4.6–10.8% of ES samples and 6.9% of PG 10k samples fell at or above
40 ms, and those slow samples set P95 (for example ES 10k P50 2.63 ms, P90 4.17 ms,
P95 55.76 ms). This pattern fits quota throttling in 100 ms periods. That run did
not record cgroup throttling, so the cause was not proven.

This run pins each container to two Docker VM CPUs (PG `2,3`, ES `4,5`) without
a quota. It records cgroup `cpu.stat` inside each container at both boundaries
of every query run:

| Rows | Run | Backend container CPU % (integrated) | Throttled periods | ES share ≥ 40 ms |
|---:|---|---:|---:|---:|
| 10,000 | es | 192.6 | 0 | 0.3% |
| 100,000 | es | 173.5 | 0 | 0.0% |
| 1,000,000 | es | 195.1 | 0 | 1.6% |
| 10,000 | pg | 189.6 | 0 | — |
| 100,000 | pg | 198.5 | 0 | — |
| 1,000,000 | pg | 187.4 | 0 | — |

Every container in every query run had zero throttled periods, and the ES
40–70 ms cluster disappeared. The distribution shape also changed. ES 10k now
has a higher median (10.08 ms vs 2.63 ms) and lower throughput (714 vs 1,250
reads/s), consistent with steady queueing of 8 clients on exactly two CPUs
rather than bursting across more VM CPUs until the quota ran out. This is not a
controlled A/B test. The harness gained more runs between the two, another
worker's T5 experiment ran during this whole run (see Environment), and Docker
VM CPUs are not dedicated physical cores. Do not compare throughput across runs.

### Resources and storage

| Rows | Run | Peak PSS MiB | RSS sum peak MiB |
|---:|---|---:|---:|
| 10,000 | es | 993.4 | 1015.4 |
| 10,000 | pg | 74.2 | 433.0 |
| 100,000 | es | 1038.4 | 1061.3 |
| 100,000 | pg | 160.7 | 1015.2 |
| 1,000,000 | es | 1157.3 | 1180.1 |
| 1,000,000 | pg | 301.7 | 2777.9 |

Both backends were near their two-CPU budget during their own query runs (table
above). PSS samples are 3–4 per run, five seconds apart. RSS sum double-counts
PG's shared pages; PSS apportions them. **The memory budgets are not equal:** ES
has a 1,280 MiB container (512 MiB heap), PG 768 MiB plus a 256 MiB /dev/shm.
ES's 175 MiB store fits its page cache; PG's 828 MiB table plus indexes does not.
A PG run with more memory needs its own measurement.

| Rows | PG total MiB | PG indexes MiB | PG GIN MiB | ES store MiB |
|---:|---:|---:|---:|---:|
| 10,000 | 12.56 | 7.11 | 4.20 | 1.99 |
| 100,000 | 87.14 | 37.86 | 13.91 | 18.43 |
| 1,000,000 | 828.34 | 340.80 | 102.59 | 175.28 |

ES store bytes are the incremental read-model footprint, not a replacement for
the required PG source. PG total includes heap and service indexes.

### Commit-to-searchable latency

| Rows | Visibility samples | P50 ms | P95 ms | P99 ms | Max ms |
|---:|---:|---:|---:|---:|---:|
| 10,000 | 60 | 666.65 | 1080.12 | 1130.02 | 1130.02 |
| 100,000 | 60 | 691.82 | 1056.29 | 1082.87 | 1082.87 |
| 1,000,000 | 60 | 586.59 | 1087.35 | 1146.05 | 1146.05 |

There are **180 separate commit-to-alias-visible samples**. Visibility P95 was
about 1.06–1.09 s, independent of the much smaller query times. With 60 samples
per scale, P99 is the maximum.

### CDC faults (10k)

| Fault | Recovery/check window ms | Missing | Extra | Changed |
|---|---:|---:|---:|---:|
| archive | 19957.4 | 0 | 0 | 0 |
| duplicate-out-of-order | 9837.3 | 0 | 0 | 0 |
| kill-backlog | 10802.2 | 0 | 0 | 0 |
| partial-429 | 8598.9 | 0 | 0 | 0 |
| partial-503 | 8904.7 | 0 | 0 | 0 |
| rebuild | 10145.0 | 0 | 0 | 0 |

While the engine was killed, 1,000 IDs had version/field differences. Slot lag
(`pg_current_wal_lsn() - confirmed_flush_lsn`) rose from 176 bytes to 1,905,632
bytes (about 1.82 MiB) and stayed there in all five paused samples; retained WAL
rose from 13,856 to 1,919,312 bytes. After restart, lag returned to 176 bytes,
one superseded revision was replayed, and reconciliation was clean about 10.8 s
after resume.

During the concurrent rebuild, a single writer connection committed 44 updates
in 3.1 s (**14.4 updates/s achieved**; the loop sleeps 50 ms after each update and
blocks during the SHARE lock). 40 of those writes began after the candidate
snapshot's source LSN, which the harness asserts is at least one. The writer
stops once the alias swap commits. The rest of the 10.1 s window is final
barrier, refresh and reconciliation with no fixture writes. The SHARE lock was
held for 662 ms. The old index stayed in place through validation and was then
retired deliberately.

### Failed attempt kept as evidence

The first cpuset run (harness 90b078a) lost 34 of 278 PG 1M requests to
`could not resize shared memory segment … No space left on device`. Parallel
bitmap heap scans allocate dynamic shared memory in /dev/shm, and Docker's
default is 64 MiB. Its raw files are in
[attempt-shm64/](results/t4-search/attempt-shm64/). The formal run gives PG a
256 MiB /dev/shm (b3dc0d7). Every other result comes from the formal run.

## Method and reproducibility

This is a local experiment, not a shared-server capacity claim. The opt-in
[T4 harness](../../marketplace-search/src/test/java/com/melbournemarketplace/search/T4Experiment.java)
calls the PgBaseline and ElasticsearchSearch methods in one JVM. HTTP, JWT,
gateway admission, TLS and response JSON serialization are excluded. ES latency
includes opening the PIT, fetching a first page and closing its cursor. PG
latency includes its read-only transaction and pooled connection lease.
PgBaseline's SQL builder is exposed as `statement()` so the harness EXPLAINs the
exact SQL text and parameters that `search()` executes, not a hand-written
equivalent.

Rerun from the repository root with Docker and JDK 21:

```sh
scripts/t4-experiments.sh -Dt4.scales=10000,100000,1000000 -Dt4.seconds=20 -Dt4.publishSamples=60 -Dt4.output=../docs/experiments/results/t4-search -Dt4.faults=true
python3 scripts/t4-summary.py docs/experiments/results/t4-search
```

This replaces result files in the requested output directory. For a disposable
pilot, use `-Dt4.scales=10000 -Dt4.seconds=2 -Dt4.publishSamples=3
-Dt4.output=target/t4-pilot`. The opt-in Maven profile selects only T4Experiment;
ordinary verify runs only the fast quantile tests. Containers use random host
ports and the CPU sets above. Do not run two copies of the harness at once,
because both would pin the same VM CPUs. Full verify still needs exclusive
access to OutboxMqIT's fixed ports.

The baseline is not unindexed SQL: the harness applies Listing's migrations and
infrastructure/search/pg-baseline.sql, including its English FTS/GIN expression
index and pinned centroid table, then runs VACUUM ANALYZE. It uses a test-only
Hikari pool of eight read-only connections. The pool is evicted before each PG
run, so prepared-statement counts belong to that run. Both engines receive the
same SearchQuery DTO. No planner switch forces or disables an index. The plan
files record three variants per case: `plan_cache_mode=force_custom_plan`,
`force_generic_plan`, and custom with max_parallel_workers_per_gather=0.

## Environment, data and workload

[environment.json](results/t4-search/environment.json) records the runtime versions,
hardware, Docker limits, clocks and co-resident containers. The machine is an Apple
M5 with 10 logical CPUs and 24 GiB host RAM; Docker exposes 10 CPUs and about
7.75 GiB RAM. PG17 is capped at 768 MiB with 128 MiB shared_buffers and a 256 MiB
/dev/shm. ES 8.17.4 has one shard, no replicas, a 512 MiB heap and a 1,280 MiB
container cap. Containers are pinned to two VM CPUs each with no CFS quota. The
native driver JVM has a 768 MiB heap and four active processors and runs outside
the VM. This workstation is shared with other development work. **Another
worker's T5 experiment (five service JVMs, a load driver and unpinned
PG/Redis containers) ran from 09:16 to about 09:48 local time, covering this
whole run (09:22–09:35).** Its load can float onto the pinned VM CPUs and
competes for host cores with the native driver. The phases run one after
another, so contention may differ between the PG and ES runs. Treat
cross-engine gaps of a few milliseconds at 10k/100k as noise. The 1M gaps are
orders of magnitude larger and are supported by plan and I/O evidence that
contention does not explain.

The deterministic SQL generator grows one catalogue from 10k to 100k to 1M rows.
It uses ten product titles, three categories, five conditions, four
public/offline statuses, six pinned Melbourne area centroids, integer AUD cents,
static image references, a repeated English description and a unique MD5 token.
Every 37th row is archived. createdAt repeats every 10k IDs, deliberately creating
sort ties at larger scales. These cyclic fields are correlated. This is one
deterministic workload, not a uniform or production distribution, and that
correlation affects plan selectivity and cost. IDs, versions and all searchable
fields are reconciled before measuring each scale. The initial snapshot and
later inserts use the real CDC engine. Ingestion is paced, so this is not a
maximum Bulk/CDC throughput test.

| Case | Shared semantics | Sort |
| --- | --- | --- |
| text-newest | English AND `garden chair`, furniture, all public statuses | createdAt DESC, ID ASC |
| filters-newest | English `desk`, furniture, GOOD, AVAILABLE, 1,000–25,000 cents | createdAt DESC, ID ASC |
| geo-distance | English `bicycle`, sports, AVAILABLE, within 5 km of Carlton's centroid | distance ASC, ID ASC |

Page size is 20; both methods fetch one extra result for continuation. The first
three pages' IDs and order are checked across backends at every scale.
Relevance scores are not compared, because ts_rank_cd and BM25 are different
rankers. The 5 km radius includes all six pinned centroids, so this is a broad
geo-sort case, not a radius-selectivity curve.

Per scale, each closed-loop run gets five seconds of single-thread warmup, then
20 seconds with eight client threads: PG and ES (order alternates at 100k), then
`pg-serial`. The single-client measurement follows, with 10 warmup and 60 timed
sequential calls per case and backend. The catalogue is static during query
measurement. Caches are warm. **Cold-cache performance is not measured.** Fixed
concurrency lowers the arrival rate when a backend slows, so each run is one
achieved load point, not an open-loop SLO. Quantiles use nearest rank over raw
successful samples; there are no confidence intervals or repeated-run variance
estimates.

## Query latency versus commit-to-searchable latency

Query samples use System.nanoTime around one query-method call. The visibility
experiment is separate. It commits a title revision in Listing's real schema,
reads that commit's PG track_commit_timestamp value, then polls the **read
alias** through ElasticsearchSearch until the unique revision appears. A seeded
0–999 ms jitter after each observation avoids always committing just after a
refresh. Polling sleeps 10 ms between requests, so polling and API overhead are
included: each sample is an upper bound. Clock probes record the DB/host
midpoint offset and round-trip uncertainty; no clock correction was applied.
Source commits are direct SQL fixture writes, not the full Listing → Trade
publish workflow.

ES's default one-second refresh separates durable Bulk acknowledgement from
search visibility. A fast query does not mean a just-committed revision is
searchable yet, and a flushed source offset is not a refresh barrier.

## Resource accounting

Integrated CPU comes from cgroup v2 `cpu.stat` read inside each container at
both run boundaries, stamped with the container clock: usage_usec,
nr_throttled and throttled_usec. [resources.jsonl](results/t4-search/resources.jsonl)
also samples Docker stats (memory, block I/O) and service-process RSS/PSS every
few seconds, plus the native driver's CPU and RSS. Process inspection uses
privileged exec only inside these disposable experiment containers. Peaks are
sampled peaks; query-resource summaries exclude each phase's first and last
second. The driver runs outside Docker and is not included in either backend's
figures. No force merge, cold-cache reset, PostGIS or alternative PG
stored-vector/index design was benchmarked, and nothing was changed on
server-lite.

## CDC fault protocol

Faults run at 10k rows using the M4-04 CdcRuntime, CdcBulkWriter, CdcRebuild
and fault proxy.

| Fault | Injection and recovery criterion |
| --- | --- |
| Hard kill + backlog | Hold the response after the target revision is durably in ES, SIGKILL the child JVM before ACK, verify unchanged offset bytes, change 1,000 rows offline, sample WAL/slot lag over five seconds, resume and reconcile |
| Duplicate/out-of-order | Send a duplicate current complete snapshot and the genuinely older saved snapshot; strict external conflicts must supersede both without changing fields |
| Partial Bulk 429 / 503 | Write the first real ES item and return transient errors for the remainder; require a multi-item Bulk and unchanged offset bytes while held, then release and reconcile |
| Archive | Retain the nonvisible versioned tombstone, replay the older visible snapshot and require no resurrection |
| Concurrent rebuild | One writer connection commits updates continuously (50 ms pause between commits) through candidate snapshot, catch-up and promote; at least one write must begin after the snapshot source LSN; reconcile under the SHARE pause, swap the alias atomically, drain and reconcile; keep the old index until explicit retirement |

Each recovery/check window ends with source ID/version/field reconciliation:
missing=0, extra=0, changed=0. Recovery times include the marker/slot-flush
barrier, refresh and a full 10k comparison, not only the first searchable
recovery. Retained WAL can remain after recovery, because restart_lsn need not
equal confirmed_flush_lsn immediately. That is separate from unprocessed lag.

Not measured here: fault recovery at 100k/1M, arbitrary physical deletes, lost
offset/ES volumes, longer outages, failover, random-arrival/open-loop traffic,
cold-cache runs, and PG with a memory budget equal to ES's.
