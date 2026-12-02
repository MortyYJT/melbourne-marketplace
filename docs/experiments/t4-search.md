# T4: local PostgreSQL / Elasticsearch and CDC experiments

## Observed results

**Largest completed scale: 1,000,000 rows.** The formal opt-in run passed in
10:30 with no query errors, no observed container OOM kills and zero full-data
ID/version/field differences before each scale's queries. All six CDC recovery
checks at 10k also reached zero differences. Owned containers were stopped.
[Run summary](results/t4-search/run-summary.txt),
[source hashes](results/t4-search/source-manifest.json) and
[all per-query tables](results/t4-search/tables.md) preserve the evidence.

| Rows | Backend | Samples | P95 ms | P99 ms | Achieved reads/s | Errors |
|---:|---|---:|---:|---:|---:|---:|
| 10,000 | es | 25,008 | 55.76 | 65.67 | 1250.2 | 0 |
| 10,000 | pg | 23,293 | 65.66 | 74.45 | 1163.5 | 0 |
| 100,000 | es | 33,259 | 8.83 | 53.87 | 1659.2 | 0 |
| 100,000 | pg | 3,623 | 103.36 | 111.23 | 180.4 | 0 |
| 1,000,000 | es | 14,838 | 58.64 | 67.25 | 741.5 | 0 |
| 1,000,000 | pg | 156 | 1913.81 | 1995.77 | 7.3 | 0 |

ES met the candidate **100 ms mixed-query P95** at these three measured load
points. PG met it at 10k, narrowly missed at 100k and missed at 1M. This is not a
general database ranking: at 10k, the selective filtered query favored PG
(P95 1.97 ms versus ES 53.28 ms), and at 1M PG text/newest still had P95 80.15 ms
while its filtered/geo cases were much slower. See the per-query table for that
spread. PG's 1M run completed only 156 requests (52 per case), so its per-case P99
is the maximum sample and its tail estimate is particularly limited.

The dataset's cyclic date/attribute correlation, SQL query shape, short warmup,
JIT/merge state and capped closed-loop load all affect these observations. The
representative PG plan uses its partial newest B-tree with filtering/incremental
sort rather than GIN; GIN exists and the planner was not forced. Other indexes,
stored tsvectors, PostGIS and other data distributions need separate measurements.
The nonmonotonic ES P95 is not evidence that more documents improve latency.

| Rows | Backend | CPU mean % (one core=100%) | RSS sum peak MiB | PSS peak MiB | Samples |
|---:|---|---:|---:|---:|---:|
| 10,000 | es | 202.6 | 1011.4 | 988.1 | 3 |
| 10,000 | pg | 200.7 | 431.4 | 81.7 | 3 |
| 100,000 | es | 204.7 | 1060.4 | 1037.2 | 4 |
| 100,000 | pg | 201.9 | 979.8 | 159.1 | 4 |
| 1,000,000 | es | 201.1 | 1183.4 | 1160.3 | 3 |
| 1,000,000 | pg | 216.2 | 2349.8 | 324.1 | 4 |

Both backends were near their two-CPU budgets during the closed-loop reads. The
Docker CPU values are sparse instantaneous samples and can read slightly above
200%; they are not integrated per-phase CPU accounting. ES's extra PSS was about
0.97–1.13 GiB across these query phases; the PG process set used about 82–324 MiB
PSS. RSS sum double-counts PG shared pages. The native driver is additional and
its CPU/RSS samples remain in aggregate.json/resources.jsonl.

| Rows | PG total MiB | PG indexes MiB | PG GIN MiB | ES store MiB |
|---:|---:|---:|---:|---:|
| 10,000 | 12.56 | 7.11 | 4.20 | 1.95 |
| 100,000 | 87.14 | 37.87 | 13.91 | 18.19 |
| 1,000,000 | 840.54 | 353.02 | 114.84 | 176.42 |

ES store bytes are the incremental read-model footprint, not a replacement for
the required PG source. PG total includes heap and service indexes; the GIN
portion is shown explicitly. They are different storage responsibilities.

| Rows | Visibility samples | P50 ms | P95 ms | P99 ms | Max ms |
|---:|---:|---:|---:|---:|---:|
| 10,000 | 60 | 724.03 | 1096.43 | 1193.59 | 1193.59 |
| 100,000 | 60 | 699.78 | 1035.83 | 1070.15 | 1070.15 |
| 1,000,000 | 60 | 617.83 | 1096.69 | 1216.53 | 1216.53 |

There are **180 separate commit-to-alias-visible samples**. Visibility P95 was
about 1.04–1.10 s, independent of the much smaller query times. Polling and query
protocol costs remain included. Clock probes showed DB/host midpoint offsets
around 0.4–0.8 ms with a best half-round-trip uncertainty of about 1.25 ms; no
clock correction was invented. With 60 samples per scale, P99 is the maximum.

| Fault | Recovery/check window ms | Missing | Extra | Changed |
|---|---:|---:|---:|---:|
| archive | 20152.1 | 0 | 0 | 0 |
| duplicate-out-of-order | 10000.4 | 0 | 0 | 0 |
| kill-backlog | 10584.8 | 0 | 0 | 0 |
| partial-429 | 8796.6 | 0 | 0 | 0 |
| partial-503 | 8739.7 | 0 | 0 | 0 |
| rebuild | 10041.4 | 0 | 0 | 0 |


During the killed-engine backlog, 1,000 IDs had version/field differences and
slot lag rose from 232 bytes to 1,905,608 bytes (about 1.82 MiB) while paused.
Restart replayed a superseded revision and the recovery/check window ended clean
in about 10.6 s. The concurrent rebuild recorded 21 fixture writes, a 518 ms
SHARE-lock hold and about 10.0 s including catch-up/final validation. The old
index was retained through validation, then retired deliberately. These windows
include checkpoint/refresh/reconciliation work as defined below; they are not
estimates of the first recovered query's latency.


## Method and reproducibility

This is a local experiment, not a shared-server capacity claim. The opt-in
[T4 harness](../../marketplace-search/src/test/java/com/melbournemarketplace/search/T4Experiment.java)
calls the unchanged PgBaseline and ElasticsearchSearch methods in one JVM. HTTP,
JWT, gateway admission, TLS and response JSON serialization are excluded. ES
latency includes opening the PIT, fetching a first page and explicitly closing
its cursor; PG includes its read-only transaction and pooled connection lease.
The raw request duration excludes CSV writing; achieved throughput includes the
load driver's bookkeeping. No service implementation or deployment changes are
selected by default.

Rerun from the repository root with Docker and JDK 21:

```sh
scripts/t4-experiments.sh -Dt4.scales=10000,100000,1000000 -Dt4.seconds=20 -Dt4.publishSamples=60 -Dt4.output=../docs/experiments/results/t4-search -Dt4.faults=true
python3 scripts/t4-summary.py docs/experiments/results/t4-search
```

This replaces result files in the requested output directory. For a disposable
pilot, use `-Dt4.scales=10000 -Dt4.seconds=2 -Dt4.publishSamples=3
-Dt4.output=target/t4-pilot`. The opt-in Maven profile selects only T4Experiment;
ordinary verify does not run it. Only two fast quantile tests join the default
suite. Containers use random host ports, never the fixed MQ test ports. The
harness stops its containers and child JVM afterwards. Do not run two copies of
the same harness/output directory. Full verify still needs exclusive access to
OutboxMqIT's fixed ports.

The baseline is not unindexed SQL: the harness applies actual Listing migrations
and infrastructure/search/pg-baseline.sql, including its English FTS/GIN expression
index and pinned centroid table. It uses a test-only Hikari pool of eight SELECT-only
connections rather than opening a new TCP connection for every query. Both engines
receive exactly the same SearchQuery DTO. The planner may choose the existing
partial newest/price indexes instead of GIN; no planner switches force an index
or deliberately disable one. Per-scale index definitions and a representative
text/newest EXPLAIN ANALYZE/BUFFERS plan are committed with the raw results.

## Environment, data and workload

[environment.json](results/t4-search/environment.json) records the runtime versions,
hardware, Docker limits, clocks and co-resident containers. The machine is an Apple
M5 with 10 logical CPUs and 24 GiB host RAM; Docker exposes 10 CPUs and about
7.75 GiB RAM. PG17 is capped at 768 MiB with 128 MiB shared_buffers; ES8.17.4 has
one shard, no replicas, a 512 MiB heap and 1,280 MiB container cap. Each container
has a two-CPU quota. The native driver JVM has a 768 MiB heap and four active
processors. This workstation is shared with other development work, not CPU- or
disk-isolated; the two-CPU quotas do not make these production-server numbers.

The deterministic SQL generator grows one catalogue from 10k to 100k and attempts
1M rows. It uses ten product titles, three categories, five conditions, four
public/offline statuses, six pinned Melbourne area centroids, integer AUD cents,
static image references, a repeated English description and a unique MD5 token.
Every 37th row is archived. createdAt repeats every 10k IDs, deliberately creating
sort ties at larger scales. These cyclic fields are correlated, including repeated
attribute combinations within timestamp groups: this is one deterministic workload,
not an independently uniform catalogue or a representative production distribution.
That correlation can affect PG plan selectivity/order-scan cost. IDs, versions and all searchable fields are reconciled
before measuring each scale. The initial snapshot and subsequent inserts use the
real CDC engine. Ingestion is paced when the pending tail reaches about 10k rows,
so this is not a maximum Bulk/CDC throughput test. VACUUM ANALYZE precedes reads.

The three cases are interleaved round-robin with equal request counts:

| Case | Shared semantics | Sort |
| --- | --- | --- |
| text-newest | English AND `garden chair`, furniture, all public statuses | createdAt DESC, ID ASC |
| filters-newest | English `desk`, furniture, GOOD, AVAILABLE, 1,000–25,000 cents | createdAt DESC, ID ASC |
| geo-distance | English `bicycle`, sports, AVAILABLE, within 5 km of Carlton's centroid | distance ASC, ID ASC |

Page size is 20; both methods fetch one extra result for continuation. The first
three pages' IDs/order are checked across backends at every scale. Relevance
scores are not compared: PostgreSQL ts_rank_cd and ES BM25 are different rankers.
The controlled vocabulary matches across the two English analyzers; this is not
a claim that arbitrary English queries always have identical matching behaviour.
The 5 km radius includes all six pinned centroids, making this a broad geo-sort
case rather than a radius-selectivity curve. No street address, GPS coordinates
or real user data is used.

Each backend has five seconds of single-thread warmup and a 20-second closed-loop
run with eight client threads. Backend order alternates at 100k. The catalogue is
static during query measurement. Caches are warm from ingestion, reconciliation
and repeated queries. No host/VM page cache is cleared while other workers are
active; **cold-cache performance is not measured**. Fixed concurrency reduces
arrival rate when the backend slows, so this is one achieved load point, not an
open-loop SLO or a search for maximum sustainable throughput. P95/P99 use nearest
rank over all successful raw samples; errors are separately counted. There are
no confidence intervals or repeated-run variance estimates. JIT/merge/cache state
carries between scales; five seconds is not proof of steady-state compilation,
so nonmonotonic latency is not evidence that adding documents makes ES faster.

## Query latency versus commit-to-searchable latency

Query samples use System.nanoTime around an existing query-method call. The
visibility experiment is separate: commit a title revision in Listing's real
schema, read its PG track_commit_timestamp value and poll the **read alias** via
ElasticsearchSearch until that unique revision appears. It records 60 samples per
scale, with a seeded 0–999 ms jitter after the previous observation to avoid
consistently committing just after refresh. Polling sleeps 10 ms between completed
requests; observed lag includes polling/API overhead and is an upper observation
bound. Host/DB clock probes record midpoint offset and round-trip uncertainty.
P99 with 60 samples is the maximum observation, not a reliable production-tail
estimate. Source commits are direct SQL fixture writes, not the full Listing →
Trade publish command/HTTP workflow. No ingestion saturation workload is implied.

The default one-second ES refresh separates durable Bulk acknowledgement from
search visibility. A fast query does not imply that a just-committed revision is
already searchable, and a flushed source offset is not a refresh barrier.

## Resource accounting

[resources.jsonl](results/t4-search/resources.jsonl) samples Docker CPU/memory and
service-process RSS/PSS, plus the native load-driver CPU/RSS. CPU 100% means one
core; the two-CPU quotas are approximately 200%. Container process inspection uses
privileged exec only inside these disposable experiment containers, never on the
shared server. It tolerates processes disappearing during /proc discovery.

RSS sums shared PG mappings repeatedly, so it is **not** an additive physical
memory estimate. PSS apportions shared mappings and is the more useful comparison;
Docker's working-memory counter also has different page-cache accounting. Samples
include observer overhead and are spaced several seconds apart: peaks are sampled
peaks, not absolute maxima. Query-resource summaries exclude the first/last second
of each phase. The driver is outside Docker and is not included in either backend's
container RSS. ES is an additional derived store: its footprint does not replace
Listing's required PG database.

Storage records PG heap plus all Listing indexes, the GIN portion separately and
ES store bytes. PG's service indexes and heap are not equivalent to a Lucene store;
they are shown to expose costs, not to claim an interchangeable storage ratio.
No force merge, cold-cache reset, PostGIS or alternative PG stored-vector/index
design is benchmarked. No memory-cap change or new container reaches server-lite.

## CDC fault protocol

Faults run at 10k rows using the unchanged M4-04 CdcRuntime, CdcBulkWriter,
CdcRebuild and its fault proxy. The proxy can now target a specific ID/version
and choose 429 or 503 item failures; the child process uses the same ISO timestamp
serialization as Boot. The pilot exposed why holding the first response is not
sufficient: a valid at-least-once replay may precede the intended new update.

| Fault | Injection and recovery criterion |
| --- | --- |
| Hard kill + backlog | Hold the response after the target revision is durably in ES, SIGKILL the child JVM before ACK, verify unchanged offset bytes, change 1,000 rows offline, sample WAL/slot lag over five seconds, resume and reconcile |
| Duplicate/out-of-order | Send a duplicate current complete snapshot and the genuinely older saved snapshot; strict external conflicts must supersede both without changing fields |
| Partial Bulk 429 / 503 | Write the first real ES item and return transient errors for the remainder; require a multi-item Bulk and unchanged offset bytes while held, then release and reconcile |
| Archive | Retain the nonvisible versioned tombstone, replay the older visible snapshot and require no resurrection |
| Concurrent rebuild | Continue ~20 fixture updates/s through candidate snapshot/catch-up, reconcile under the SHARE pause, atomically swap alias, drain writes and reconcile; retain old index until explicit retirement |

Each recovery/check window ends with source ID/version/field reconciliation:
missing=0, extra=0, changed=0. Recovery times include the strong marker/slot-flush
barrier, refresh and full 10k comparison, not merely the first searchable recovery.
The archive window includes convergence and the subsequent late replay check;
the rebuild window includes snapshot/catch-up and final validation. They should
not be read as pure outage durations. Retained WAL can remain after recovery
because restart_lsn need not immediately equal confirmed_flush_lsn; it is distinct
from unprocessed lag. The one-GiB slot cap is a disk bound, not a durability promise.

Fault recovery at 100k/1M, arbitrary physical deletes, lost offset/ES volumes,
longer outages, failover, random-arrival/open-loop traffic and cold-cache runs are
not measured here. M4-04's default integration tests cover fatal physical removal
and missing generation state; those tests are not counted as T4 measurements.
