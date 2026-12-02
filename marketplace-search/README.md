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
its own ordered Bulk acknowledgement/rebuild protocol from ADR-011. There is no
CDC, connector, SQL-to-ES dual write or production ingestion in this task.

Run real Elasticsearch/PostgreSQL tests (Docker required):

```sh
./mvnw -B -pl marketplace-search,marketplace-gateway -am verify
```
