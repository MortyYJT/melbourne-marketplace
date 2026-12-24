# Search service (local experiment)

`GET /api/v1/search/listings` queries Elasticsearch, independently of the existing
SQL listing browse. The public [contract](../docs/contracts/search-api.yaml) covers
English full text over title/description, category/condition/status/price filters,
suburb radius and relevance/distance/newest sorts. Every query filters
`visible=true AND deleted=false`. Search never authorizes a trade.

## Run with fixtures

Prepare `infrastructure/.env` as described in the [local infrastructure guide](../infrastructure/README.md).
From the repository root, start the existing local search profile (ES 8.17.4,
512 MiB heap), then run Search on port 8084:

```sh
docker compose -f infrastructure/compose.yaml --profile search up -d elasticsearch
./mvnw -B -pl marketplace-search -am install -DskipTests
./mvnw -pl marketplace-search spring-boot:run -Dspring-boot.run.profiles=fixture
curl 'http://localhost:8084/api/v1/search/listings?q=chairs&size=2'
curl 'http://localhost:8084/api/v1/search/listings?originSuburb=Carlton&radiusKm=5&sort=DISTANCE'
```

The `fixture` profile creates a fresh `listings-v1-<UUID>` index, writes the
complete bundled snapshots, refreshes it, then atomically moves `listings-read`
to it. It intentionally does not delete older generations. To use another file,
set `marketplace.search.fixture-file=file:...`. Ordinary startup does not create
or seed an index. `SEARCH_ES_URI` defaults to `http://localhost:9200`.

The gateway route is off by default, including server-lite: GET returns 404.
Enable it locally with `MARKETPLACE_SEARCH_ENABLED=true` and optionally
`MARKETPLACE_SEARCH_URI=http://localhost:8084`. An enabled route has a one-second
timeout and returns 503 `UPSTREAM_UNAVAILABLE` on backend failure. It never
translates a search into SQL browse. No deployment changes are included.

## Mapping, geography and pagination

`search/mapping-v1.json` implements ADR-011: strict fields, English analyzer,
noncoercing long cents/versions, keyword ID tie-breaker and optional `geo_point`.
Both Java API and low-level REST clients are explicitly pinned to **8.17.4**;
other dependencies use the repository's Spring Boot BOM. Real ES tests exercise
that combination, analyzer stems, external-version conflicts and mapping errors.

The six approximate Melbourne suburb centroids are pinned from ABS ASGS 2021
boundaries; [source, attribution and derivation](src/main/resources/search/CENTROIDS.md)
are adjacent to the CSV and original response. `SearchIndex.write` derives the
point from the suburb and ignores a caller-supplied location. Unknown suburbs
remain searchable without geo filters, but are excluded from radius/distance
queries. Requests accept only a suburb name, never coordinates or an address.

The first query opens a PIT against `listings-read`. Subsequent requests repeat
the same normalized filters/sort/size plus `nextCursor`; the signed cursor contains
the PIT, exact `search_after` values and an absolute **60-second** deadline.
The explicit ID tie-breaker precedes ES's implicit shard tie-breaker. The final
page closes the PIT; abandoned PITs expire. A frozen PIT can still contain a row
archived after page one; a fresh search reflects the refreshed index. There is
no offset pagination or exact total count.

Before any public exposure, enforce an open-PIT budget together with M5-02 rate
limiting; `search.max_open_pit_context` is an [OpenSearch setting](https://docs.opensearch.org/latest/search-plugins/searching-data/point-in-time/),
so the pinned Elasticsearch 8.17.4 needs a separately enforced admission limit
rather than that knob.

The default signing key is random per process, so restart invalidates cursors.
For multiple instances or stable restarts, configure the same `SEARCH_CURSOR_KEY`
(base64 of at least 32 random bytes) on each. Invalid, expired, mismatched or
unavailable-PIT cursors return 400; restart from page one.

## PostgreSQL comparison baseline

This is an opt-in experiment, not the public search implementation. It uses the
same query DTO at `GET /experiments/v1/search/pg`, binds Search to loopback, and
connects to `listing_db` with a SELECT-only role and enforced read-only
transactions. The baseline ranks English FTS with weighted title/description,
uses a GIN expression index and shares the pinned centroid table.

With local PostgreSQL/Listing migrations already running, set the admin URL and
a local reader password, then run the setup (requires a local admin able to create
roles/indexes, `psql` and Python 3):

```sh
export BASELINE_ADMIN_URL='postgresql://postgres@localhost:5432/listing_db'
export BASELINE_PASSWORD='<local reader password>'
infrastructure/search/setup-pg-baseline.sh
export BASELINE_DB_PASSWORD="$BASELINE_PASSWORD"
./mvnw -pl marketplace-search spring-boot:run -Dspring-boot.run.profiles=pg-baseline
curl 'http://localhost:8084/experiments/v1/search/pg?q=chairs&size=2'
```

Supply the admin connection password through normal psql authentication. The
setup creates the local index/reference table and `listing_search_baseline` role;
it does not change Listing code or Flyway migrations. `BASELINE_DB_URL`,
`BASELINE_DB_USERNAME` and `BASELINE_DB_PASSWORD` configure the reader connection.
The setup preserves an existing role's password.

PG cursors use the same 60-second, query-bound format with a separate engine tag,
but each page runs at READ COMMITTED. Use immutable fixtures for M4-05 comparisons:
this keyset baseline **does not provide PIT snapshot isolation across concurrent
writes**, and its relevance scores are not numerically comparable to ES BM25.

## Entry points and next task

`SearchController → ElasticsearchSearch → listings-read` is the public read path;
`CursorCodec` owns cursor integrity. `FixtureConfiguration → SearchIndex` writes
complete `Snapshot` records with `version_type=external` and external version
equal to `readVersion`; duplicate/older revisions are rejected. M4-04 can reuse
the mapping, snapshot shape and centroid derivation for CDC, but must implement
its own ordered Bulk acknowledgement/rebuild protocol from ADR-011. The local CDC implementation below follows that protocol; there is no SQL-to-ES
dual write or shared-server ingestion.

Run real Elasticsearch/PostgreSQL tests (Docker required):

```sh
./mvnw -B -pl marketplace-search,marketplace-gateway -am verify
```

## Local CDC (M4-04)

The `cdc-local` profile explicitly enables one Debezium 3.2.4.Final PostgreSQL
engine per process. Default Search startup creates no engine, CDC connection or
offset file. Do not combine `fixture`, `pg-baseline` and `cdc-local` profiles.

Prepare `infrastructure/.env` and run the existing `core` and `search` profiles.
Local PostgreSQL now has logical WAL, two replication slots/senders and a 1 GiB
slot-WAL budget; restart the container to apply these server settings. Listing's
real migrations (including V5/read_version) must already be applied to listing_db.
Then, as the local PG administrator:

```sh
export CDC_ADMIN_URL='postgresql://postgres@localhost:5432/listing_db'
export CDC_PASSWORD='<local CDC password>'
infrastructure/search/setup-cdc.sh
```

The script sets FULL replica identity, seeds `search_cdc_heartbeat`, creates the
explicit two-table publication and grants `listing_search_cdc` LOGIN/REPLICATION,
CONNECT, SELECT on captured tables and UPDATE on the heartbeat only. These are
SQL-level grants: no Listing writes, control INSERT or other service DB CONNECT.
The REPLICATION attribute is broader: it permits creating a logical slot and
decoding every row change in listing_db, and dropping or occupying any cluster
slot (the local limit is two). Publication/table filters are not a security
boundary. Existing role passwords are preserved.
The connector never creates a publication and never drops its slot on stop.

Build the Search JAR, then run a fresh generation (lowercase letter followed by
at most 31 lowercase letters/digits; never reuse a retired generation name):

```sh
./mvnw -B -pl marketplace-search -am package -DskipTests
export CDC_GENERATION=g20261203a
export CDC_STATE_DIRECTORY=./infrastructure/search/state
export CDC_ACTION=rebuild
export CDC_REBUILD_JDBC_URL='jdbc:postgresql://localhost:5432/listing_db'
export CDC_REBUILD_DB_PASSWORD='<local PG administrator password>'
java -jar marketplace-search/target/marketplace-search-0.1.0-SNAPSHOT.jar --spring.profiles.active=cdc-local
```

Normal DB settings are `CDC_DB_HOST` (localhost), `CDC_DB_PORT` (5432),
`CDC_DB_NAME` (listing_db), `CDC_DB_USERNAME` (listing_search_cdc) and CDC_PASSWORD.
The admin connection is used only for rebuild's short write pause, never for
logical replication. Native runs keep state outside `target/` so Maven clean
cannot destroy offsets. Do not remove that directory or the ES volume to clear
an error: lost state requires a new generation and rebuild.

For a containerized process, use the **local-only** overlay:

```sh
# Set the admin JDBC hostname to postgres when requesting a rebuild in Docker.
export CDC_REBUILD_JDBC_URL='jdbc:postgresql://postgres:5432/listing_db'
docker compose -f infrastructure/compose.yaml -f infrastructure/compose.cdc-local.yaml --profile core --profile search --profile cdc up -d search-cdc
```

This mounts the built JAR, persists offsets/manifests in `search-cdc-state`, keeps
ES data in its existing volume, and binds the API only to loopback port 8084.
It adds no server-lite service. Keep these volumes together; `down` preserves
them, `down -v` destroys them and requires a rebuild. Do not put passwords in a
JDBC URL, command-line argument or tracked file.

### Delivery, failure and recovery

A generation owns `listings-v1-<generation>`, `marketplace_search_<generation>`
and `<state-directory>/<generation>/offsets.dat`; its manifest binds that identity
to the source DB. An OS file lock prevents a second process owning the same
state. Resume with `CDC_ACTION=follow`, the same generation, DB and state volume.
If an existing index, slot or offset file is missing, startup refuses to guess
where to resume. Investigate, then rebuild with a new generation.

The connector queue is bounded at 400 records / 4 MiB, with one ordered processing
thread and callback batches of at most 100 records. The synchronous writer splits
NDJSON Bulks at **100 documents or 1 MiB including metadata/newlines**; a single
oversized operation halts. Only one Bulk is in flight. A partial 429/5xx or unknown
transport outcome retries the identical chunk, with interruptible 100 ms–5 s
backoff. Already-applied items replay as strict external-version conflicts.
Only `version_conflict_engine_exception` reporting a higher/equal external version
is superseded; another 409, a mapping error, a physical DELETE/TRUNCATE or an
incomplete/TOAST-placeholder image stops the engine visibly.

Every item must be durable or superseded before **any** record in that callback
is marked processed and the batch finished. Control/heartbeat records preserve
that ordering but never write ES. File offsets flush every second; a crash after
ES acknowledgement but before the flush replays safely. Archive writes a retained
four-field `{id, readVersion, visible:false, deleted:true}` tombstone, never an ES
DELETE, so an arbitrarily late old snapshot cannot resurrect it.

`/actuator/health` includes a `cdc` component (DOWN after a fatal engine stop);
the indicator carries generation, snapshot state, acknowledged LSN and retry
count (opt into `management.endpoint.health.show-details=always` locally to see
them). Logs record snapshot metadata and fatal stops. A fatal mapping/source error is not a DLQ-and-advance path:
correct the transform/schema and resume the same intact generation, or rebuild.
Do not edit offsets or fabricate a higher readVersion. A stopped engine is not
silently restarted. The surrounding HTTP process stays available for diagnostics.

### Rebuild, reconciliation and deliberate retirement

For a candidate, select a **new** generation and `CDC_ACTION=rebuild`. Keep the
old process following its own physical index. Each process owns exactly one
engine; the two slots permit old and candidate to coexist during this local
experiment. In Docker, `docker compose ... run -d --name search-cdc-candidate
search-cdc` starts the candidate without publishing another host port; the old
API continues reading the shared alias.

The candidate runs Debezium's consistent initial snapshot, waits for its metadata
completion, records W1, forces a captured heartbeat beyond W1 and waits for that
checkpoint to be acknowledged and reflected in slot confirmed_flush_lsn. It then
holds a short admin SHARE lock on Listing (pausing fixture writes), waits up to
two seconds for another marker's sink ACK, refreshes, reconciles IDs/versions/
searchable fields and performs one atomic alias update. This locked step does
not wait for slot flush: sink ACK plus reconciliation proves cutover correctness,
and any unflushed offset safely replays under external version fencing. Writes
resume when the lock transaction commits. No guessed SQL-scan watermark is used. The old generation remains running and is not deleted.

`CDC_ACTION=reconcile` runs an on-demand, read-only comparison and exits; mismatch
is a nonzero failure, not a repair. It uses a repeatable-read PG view and an ES PIT,
with bounded 100-hit pages and ID sets; during active writes, a mismatch can reflect
lag between those snapshots, so use the rebuild's write pause for cutover proof.
Missing, extra and changed IDs are reported. No document/version is patched.

After manual validation, stop the old process and invoke `CDC_ACTION=retire` for
its exact generation with the same DB/state volume. This exclusive operation
closes ownership, drops that slot, deletes the old physical index and removes
that generation's offset directory; it does not remove the shared ES/state volumes.
Do not retire an index still used by the read alias. Start/keep the candidate with
`follow` after cutover; do not request another rebuild of an already promoted index.

Monitor retained WAL and slot health with ADR-011's `pg_replication_slots` query.
Warn at 256 MiB retained WAL or 60 s without progress when changes are pending;
at 768 MiB investigate/stop and rebuild if necessary. The 1 GiB cap can invalidate
an abandoned slot; it bounds disk usage, not data loss. No automatic failover,
slot deletion, tombstone retention or shared-server CDC is included.

The generation's `reconciliation.json` captures the observed initial snapshot
source LSN, W1, the pre-lock flushed checkpoint and the locked sink-ACK checkpoint.
On resume, an unobserved original snapshot LSN is null, never guessed; a streamed envelope
establishes that the connector has already completed its initial snapshot.

### Verification entry points

`CdcConfiguration → CdcRuntime → CdcEngine → CdcBatchConsumer → CdcBulkWriter`
is the ordered ingestion path; `CdcSnapshotMapper` is the complete-image boundary.
`CdcRebuild` owns heartbeat barriers, reconciliation and cutover. Docker is required:

```sh
./mvnw -B -pl marketplace-search -am -Dtest=CdcIntegrationTests,CdcSnapshotMapperTests -Dsurefire.failIfNoSpecifiedTests=false test
./mvnw -B verify
```

Tests use PG17/ES8.17.4 and the real Listing migrations/admin setup. They include
FULL-identity TOAST updates, partial Bulk replay, fatal mapping/delete and nonversion
409 handling, actual file-offset preservation, a forcibly killed child JVM between
ES durability and offset acknowledgement, UTF-8/count budgets, heartbeat-only ACKs,
concurrent-write rebuild/cutover, mismatch reporting, exclusive generation ownership,
resume/retirement and the opt-in application profile.

A genuine early-ACK mutation (moving markProcessed/markBatchFinished before
writer.write) makes `partialBulkRetriesBeforeAnyRecordCanAdvanceItsOffset` fail:
expected zero processed records while a Bulk item is undurable, observed two.
The mutation is not part of the implementation; the correct code acknowledges
only after all chunks finish. Full verifies must not overlap another OutboxMqIT
run because its existing RocketMQ test uses fixed host ports.
