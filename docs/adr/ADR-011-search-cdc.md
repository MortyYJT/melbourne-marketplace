# ADR-011 Local search read model and embedded PostgreSQL CDC

Status: accepted (2026-12-02, lead review after M4-00), PRD T4, D07

## Context and pinned matrix

Search is a derived, eventually consistent public read model, not tradability
authority. Listing already contains metadata plus Trade's version-guarded
projection in one PostgreSQL row. Do not join Trade's database or dual-write ES
from Listing's request transaction. The shared server has no ES memory budget.

| Component | Proposed exact pin | Compatibility evidence |
|---|---|---|
| Application JDK | Temurin 21.0.13.1+2 | Standalone PoC compiled and ran with release 21 |
| Elasticsearch server | 8.17.4, existing `docker.elastic.co/elasticsearch/elasticsearch:8.17.4` | Native arm64 container; existing infrastructure pin retained; 512 MiB heap / 1,280 MiB cap |
| Java API client + low-level REST client | 8.17.4 / 8.17.4 | Real index/get and external-version conflict on that server, using JDK 21 |
| Debezium embedded + PostgreSQL connector | 3.2.4.Final / 3.2.4.Final | Initial snapshot and committed WAL changes from PG 17.12, no Kafka broker |
| PostgreSQL / JDBC | 17.12 (`postgres:17`) / 42.7.11 | Real logical replication slot with `pgoutput` |
| Testcontainers | 1.21.4 | Random host ports; disposable PG and ES |

Choose the existing ES 8.17.4 rather than changing the infrastructure major/minor.
The [8.17 client](https://www.elastic.co/guide/en/elasticsearch/client/java-api-client/8.17/installation.html)
requires Java 8 or later; this PoC demonstrates JDK 21. The server uses its image's
bundled JDK. These are reproducibility pins, **not a claim of current security
support**: 8.17 documentation is archived. Any future public search deployment
needs a maintained-version review. M4-03/04 must reconcile the application BOM
with this standalone dependency tree; no Spring Boot integration is claimed here.

## Decision

### One versioned snapshot, explicit mapping

Use `listings.read_version` from ADR-010, not timestamp, LSN, Trade version or the
max of two versions. A DB trigger increments it for metadata changes and projection
updates alike. Keep it within the existing safe integer ceiling. A committed CDC
`after` image is the complete search snapshot at that revision. No second HTTP
fetch or cross-service join is needed. Trade → Listing lag remains a separate
part of publish-to-search latency; CDC cannot repair a missing Trade projection.

Set `ALTER TABLE listings REPLICA IDENTITY FULL`: unchanged TOASTed descriptions
must be present in projection-only updates. With default identity, Debezium may
emit an unavailable-value placeholder; reading the missing field back later would
mix revisions. The [connector's TOAST rules](https://debezium.io/documentation/reference/3.2/connectors/postgresql.html#postgresql-toasted-values)
explain this choice. Extra WAL is a measured cost, not free correctness.

Create a versioned physical index `listings-v1-<run>` and query through
`listings-read`. Start with one shard, zero replicas locally, `dynamic: strict`,
`index.translog.durability: request`, and default one-second refresh. Bulk success
means durable acknowledgement; refresh/PIT governs search visibility separately.

| Fields | Mapping / rules |
|---|---|
| id, sellerId, category, condition, status, suburb | `keyword`; explicit ID field is the stable sort tie-breaker |
| title | `text`, English analyzer, with a bounded `keyword` subfield for exact matching |
| description | `text`, English analyzer; test tokenization with English samples in M4-03 |
| priceCents | `long`, never floating-point money |
| readVersion, contentVersion, tradabilityVersion | `long`; external ES version is readVersion |
| createdAt, updatedAt | `date`, UTC; updatedAt remains Listing metadata time |
| visible, deleted | `boolean`; every query requires visible=true and deleted=false |
| location | `geo_point`, derived only from a pinned suburb-centroid dataset, omitted if no centroid exists; no street address or inferred precise location |
| imageRefs | non-analyzed keyword values; no binary image contents |

Visible means nonarchived and status AVAILABLE/RESERVED/SOLD, matching public
Listing rules. Owner-only search is out of scope. Private fields are excluded even
if CDC contains them. Geography is area-level approximation, not exact distance
to a seller's address. Geo radius/sort excludes rows with unknown centroids.

### Embedded engine and durable acknowledgement

Run one **Debezium Embedded Engine inside the local search process**, under an
explicit CDC-enabled local profile. [Engine ChangeConsumer](https://debezium.io/documentation/reference/3.2/development/engine.html#advanced-record-consuming)
provides `markProcessed(record)` and `markBatchFinished()`. Start with one ordered
consumer and one in-flight Bulk batch, at most 100 documents or 1 MiB. Bound the
connector queue as well; do not accumulate failed batches in an unbounded executor.

Use `FileOffsetBackingStore` on a persistent local volume, one offset file per
connector/index generation. Keep its directory with the corresponding ES data
volume and slot identity. Only one search process owns a slot/file. This is a
single-node experiment, not automatic failover. PostgreSQL needs no Kafka-backed
schema history. Kafka Connect libraries are engine dependencies, not a Kafka
cluster requirement.

For each ordered batch, identify control-table and connector heartbeat records
explicitly and `markProcessed` them in order without an ES write. They are not
listing snapshots and do not trigger the listing mapping/validation error rule.
Never acknowledge them past an earlier unprocessed listing record.

For listing records:

1. Convert complete snapshots and issue Bulk index operations with `_id=id`,
   `version=readVersion`, `version_type=external`.
2. Check **each** item. A 2xx is durably applied. An external-version 409 is already
   applied/superseded and safe to acknowledge. Do not treat other 409 causes as
   success. Retry 429, 5xx or unknown transport outcomes with the same ID/version;
   an earlier unknown success becomes a harmless version conflict on retry.
3. A mapping/validation error stops progress visibly; no silent DLQ-and-advance.
   Keep the entire batch unacknowledged until every item has succeeded or been
   proven superseded. Previously successful items may replay.
4. Only then mark records processed and the batch finished. File flush may lag
   acknowledgement (start at 1 s); a crash in that gap causes replay, not loss.
   Offset persistence must never get ahead of a durable ES acknowledgement.

Do not use external_gte to overwrite equal-version documents. Equal versions must
mean the same source state; a transformation/mapping change requires a fresh
index generation. [External versioning](https://www.elastic.co/guide/en/elasticsearch/reference/8.17/docs-index_.html#_versioning)
rejects both duplicate and older revisions. A crash after ES apply but before
mark/flush is safe to replay. Loss of the offset file, a lost slot or a lost ES
volume requires a rebuild, not guessing a new resume LSN.

Embedded was selected because it allows this acknowledgement boundary in a small
Java process. Kafka Connect adds a Kafka deployment we do not have. Debezium
Server is a reasonable separate runtime without Kafka, but introduces another
process and sink integration to own; it offers no simplification for this custom
ES version/tombstone protocol. Do not add a second CDC platform now.

### Slot, publication and WAL budget

Local PG17 uses `wal_level=logical`; allow two slots/senders for a temporary rebuild
alongside the current connector. A dedicated local CDC role has LOGIN, REPLICATION,
CONNECT to listing_db and SELECT on captured tables; no access to user/trade DBs.
Grant UPDATE on the heartbeat control table only, plus INSERT on that table only
if the connector seeds the row (otherwise the admin seeds it).
An admin creates a publication for `public.listings` and a small CDC heartbeat
control table only, not all service tables. Configure `publication.autocreate.mode=disabled`,
`plugin.name=pgoutput`, unique `slot.name`, `slot.drop.on.stop=false`, snapshot=initial.
The PoC uses the disposable container's admin role, not a demonstrated least-privilege deployment.

Use a 10 s heartbeat with an UPDATE of the captured control row in listing_db.
This permits LSN acknowledgement when Listing is idle but other databases generate
WAL. Never advance a heartbeat past an unacknowledged earlier data batch. Set local
`max_slot_wal_keep_size=1GB` to protect the VM; it can invalidate an abandoned slot,
so it is a disk bound, not a data-loss prevention promise.

Monitor retained bytes, slot activity, `wal_status`, `safe_wal_size`, connector
errors, last durable offset age, Bulk failures and publish-to-search latency:

```sql
SELECT slot_name, active, wal_status, safe_wal_size,
       pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn) AS retained_bytes,
       confirmed_flush_lsn
FROM pg_replication_slots WHERE slot_type = 'logical';
```

Warn at 256 MiB retained WAL or 60 s without progress while changes are pending;
at 768 MiB investigate/stop the experiment and rebuild if needed. Do not drop a
slot to hide lag and then resume stale offsets. Remove experimental slots explicitly
when retiring an index generation. Thresholds are local starting budgets, not SLOs.

### Deletes, tombstones and rebuild

Keep one ES document per ID even for hidden/archived rows, with visible=false and
its latest version. Archive is the existing soft delete: index a small retained
tombstone at its committed readVersion, never an ES DELETE. Retain that version
for the index generation's lifetime, so an arbitrarily late older update cannot
resurrect a public result after ES's delete-version retention expires.

Physical DELETE on listings is unsupported; the consumer fails visibly and the
index is rebuilt. Do not derive a new tombstone version from a deleted row.

Rebuild into a **new** physical index with a **new** slot and offset file, retaining
the old connector/index until cutover:

1. Debezium's initial consistent snapshot establishes baseline LSN W0 and streams
   retained WAL from that boundary. Record the snapshot boundary/completion from
   connector metadata; do not pair an arbitrary SQL scan with a later LSN.
2. Persist snapshot writes under the same per-item ACK rules. Continue incremental
   ingestion while the old read alias stays available; version guards make
   duplicate snapshot/WAL records harmless.
3. After snapshot completion record catch-up target W1 = pg_current_wal_lsn().
   Force a captured heartbeat beyond W1 and wait until its ordered batch is
   durably acknowledged/offset-flushed. This detects an idle stream too.
4. In the local experiment, briefly pause fixture writes for final ID/version/field
   reconciliation against PostgreSQL, drain through a final heartbeat, refresh
   the new index and verify query samples. Writes run throughout the baseline
   and catch-up phases; the short validation pause avoids comparing moving
   datasets. Do not claim a zero-pause rebuild from this first design.
5. Atomically remove old/add new `listings-read` alias in one ES aliases request.
   Route the current connector to its new physical index from the start, never
   through the read alias. Retain the old connector/index for a short manual
   validation window so rollback switches to a still-updating index. Then close
   it, drop its slot and remove its offset directory/index deliberately.

Periodic reconciliation compares IDs, readVersion and searchable fields, including
hidden tombstones. A mismatch is investigated/rebuilt, not patched with a guessed
higher version. Baseline, catch-up, refresh and alias switching remain M4-04 fault
acceptance work; M4-00 does not claim to have run this rebuild.

### Deployment and query availability

Before any public exposure, enforce an open-PIT budget together with M5-02 rate
limiting; `search.max_open_pit_context` is an [OpenSearch setting](https://docs.opensearch.org/latest/search-plugins/searching-data/point-in-time/),
so the pinned Elasticsearch 8.17.4 needs a separately enforced admission limit
rather than that knob.

Search/ES/CDC run locally and for experiments only. No shared-server deployment,
DB replication change, new always-on JVM or memory-cap increase in this task.
Search startup, its CDC profile and gateway routing are off by default in server-lite.
In M4-03 an enabled search route has a short bounded timeout and returns
503 UPSTREAM_UNAVAILABLE when its backend is down. When search is not deployed,
return 404: this is the server-lite default, with **no search gateway route**.
The caller can use existing SQL browse. Do not silently translate full-text/geo/PIT
queries into weaker SQL results.
SQL browse, detail and the full trade loop keep working. Search results never
substitute for Trade's authoritative acceptance checks.

## Evidence and implementation boundary

[PoC source, reproduction and output](../experiments/m4-00-poc/README.md) capture
an initial row plus metadata, projection and archive updates through a real PG17
slot into ES. An unchanged TOASTed description survives, offsets are persisted on
engine close, the slot's confirmed_flush_lsn is asserted >= the v4 event's
source.lsn after close, and an older ES external version is rejected. Ordered
connector heartbeats are acknowledged without ES writes. This is four source
snapshots, not a throughput, restart, partial-Bulk, rebuild or full Boot compatibility
benchmark. Only docs and an isolated test module change; M4-03/04 implement the design.

## Decisions for lead review

1. Pin local ES/client 8.17.4 and Debezium 3.2.4.Final; retain JDK21/PG17, with
   application BOM integration checked in M4-03/04 and a maintained-version review
   before any future public search deployment.
2. Index complete Listing-row snapshots using ADR-010 readVersion and FULL replica
   identity; use strict mappings, area centroids and persistent nonvisible tombstones.
3. Select one embedded engine with a persistent offset file per index generation,
   ordered bounded batches and acknowledgement only after every ES item is durable
   or superseded; no Kafka and no silent skipping of bad records.
4. Rebuild via a new slot/consistent snapshot, explicit catch-up heartbeat and
   alias switch after reconciliation (short final fixture-write pause); keep search
   local/optional: an enabled route returns 503 on backend failure; an undeployed
   search route returns 404. Preserve SQL browse.

## M4-04 implementation notes

The local `cdc-local` profile now implements this protocol; default Search has
no embedded engine. Old and candidate generations run in **separate processes**,
one engine each, so the two local slots support rebuild overlap without adding
a second engine to one process. The admin setup is under infrastructure/search;
Listing migrations remain unchanged.

The cutover write pause is an admin `LOCK TABLE listings IN SHARE MODE`, not a
promise that active writers have stopped voluntarily. The CDC role's SQL-level
grants retain only source reads and heartbeat UPDATE; REPLICATION additionally permits
logical slot creation/decoding all row changes in listing_db and dropping or
occupying any cluster slot (the local limit is two). The publication is not a
security boundary. The pre-lock barrier waits for slot flush, and the expensive
refresh runs before the lock with the admin budget (35 s socket timeout). The SHARE
lock is taken with `lock_timeout` 2 s. Under the lock:
- the marker wait is limited to 2 s and requires sink ACK only;
- the refresh to 3 s;
- reconciliation pages to the 2 s ES query timeout each (bounded per page, not in total);
- the alias swap to 3 s.

The alias changes atomically before the lock transaction ends. Any timeout aborts the
promote and rolls back, releasing the lock. If the swap request was sent and then timed
out, ES may still apply it, so the alias is read back and the observed generation
reported. Unflushed offsets can replay safely because external versions fence them.
On-demand comparisons without the pause can report ordinary propagation lag.
A generation's reconciliation.json records the actual snapshot source LSN when
observed, W1, the pre-lock flushed checkpoint and the locked sink-ACK checkpoint;
a resumed engine may have no original snapshot LSN in memory, so it records null rather than
inventing one. Stream metadata establishes snapshot completion on resume.

Archive's retained ES tombstone contains only id, readVersion, visible=false and
deleted=true. Physical deletes still halt. Explicit retirement requires stopping
the old process, refuses an index still used by listings-read, and removes only
that generation's slot/index/offset directory. There is no automatic retention
or repair. See marketplace-search/README.md for local commands and fault checks.
