# Melbourne Marketplace

[![CI](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml)

Melbourne Marketplace is a local C2C second-hand marketplace for Melbourne residents and students, built on Java microservices. The live site at https://market.mortyyjt.site runs four Spring Boot services (gateway, user, listing, trade) with PostgreSQL, Redis and RocketMQ, and traffic governance switched on. A fifth service, search (Elasticsearch fed by Debezium CDC), and the observability stack run locally only. The site supports accounts, listings, offers and the full trade loop. The system takes no money: the buyer pays the seller directly, in person or by transfer, then confirms the payment on the site.

- [Architecture](docs/ARCHITECTURE.md): what runs where, data authority, sync/async paths, deployment.
- [Technical report](docs/REPORT.md): T1–T5 problems, designs, measured evidence and limits.
- [ADRs](docs/adr/), [experiments](docs/experiments/), [roadmap](docs/ROADMAP.md).

## Prerequisites

- JDK 21 (Eclipse Temurin recommended).
- A POSIX shell with `curl` or `wget` and `unzip` on macOS/Linux; PowerShell on Windows.
- Internet access for the first Maven Wrapper build. Global Maven is not required.
- Docker with Compose for PostgreSQL, Redis, RocketMQ and Testcontainers; the local dev script starts its own stack. Python 3 and OpenSSL are also needed for that script.

Install Temurin locally on Apple Silicon macOS without changing system Java:

```sh
mkdir -p "$HOME/.local/jdks/temurin-21"
curl -fL 'https://api.adoptium.net/v3/binary/latest/21/ga/mac/aarch64/jdk/hotspot/normal/eclipse' -o /tmp/temurin-21.tar.gz
tar -xzf /tmp/temurin-21.tar.gz -C "$HOME/.local/jdks/temurin-21" --strip-components=1
export JAVA_HOME="$HOME/.local/jdks/temurin-21/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
java -version
```

On other systems, point `JAVA_HOME` at your JDK 21 installation. Reapply these exports in each new shell (or add them to your own shell configuration).

## Build and run

```sh
./mvnw -B verify
scripts/dev-up.sh
# Open http://localhost:8088/   (Chinese by default; the header toggle switches to English)
```

In another terminal:

```sh
curl --fail http://localhost:8088/api/v1/health
# Aggregate status UP with user/listing/trade readings.
```

Use `./mvnw -pl marketplace-user -am verify` to build one service and its reactor dependencies. Stop the local stack with `scripts/dev-compose.sh down`. On Windows use `mvnw.cmd -B verify`.

## Modules

| Module | Role | HTTP port / stack |
|---|---|---|
| `marketplace-common` | Shared technical library (plain JAR, no domain types) | — |
| `marketplace-gateway` | Gateway | 8080 / WebFlux (Netty) |
| `marketplace-user` | Accounts and identity | 8081 / MVC (Tomcat) |
| `marketplace-listing` | Listing metadata and public projections | 8082 / MVC (Tomcat) |
| `marketplace-trade` | Authoritative tradability and trades | 8083 / MVC (Tomcat) |
| `marketplace-search` | Derived search index (local only) | 8084 / MVC (Tomcat) |

Each application exposes `/actuator/health`. Service tests use isolated Testcontainers; Docker must be running. The parent POM manages versions, while each module declares the libraries it actually uses; see [ADR-001](docs/adr/ADR-001-version-matrix.md) for the selected versions and remaining compatibility work.

## Live deployment

The [server-lite deployment guide](deploy/README.md) describes the static landing page, nginx ingress through the existing Caddy network, four bounded-memory JVM containers, health verification and rollback. It is a single-node deployment (not highly available) with PostgreSQL, Redis and RocketMQ, each JVM capped at 384 MiB with governance enabled. Releases are built from committed snapshots with `deploy/ship.sh`; see that guide for activation, health checks and rollback.

## Run the full stack locally

Requirements: Docker with Compose, JDK 21 (`JAVA_HOME`), Python 3, curl and OpenSSL.
On the project's macOS setup, the script also finds the existing Temurin 21 under
`$HOME/.local/jdks/temurin-21/Contents/Home`. No Node, frontend build or Nacos is needed.

```sh
scripts/dev-up.sh
# Open http://localhost:8088/   (Chinese by default; the header toggle switches to English)
scripts/seed-dev-data.py          # Optional: a dozen listings for the local stack (refuses non-local URLs)
```

This builds the backend JARs and runtime images, generates local-only signing keys
and credentials, starts PostgreSQL/Redis/RocketMQ, provisions databases/topics,
and waits for the aggregate health check. Only nginx is published, on loopback;
the isolated `marketplace-dev` project can coexist with dev core/Testcontainers.
Use `DEV_PORT=8090 scripts/dev-up.sh` to choose another browser port. Generated
configuration, secrets and JARs stay in git-ignored `scripts/target/`; keep that
folder with its credentials while keeping the database volumes.

```sh
scripts/dev-compose.sh logs --tail=80
scripts/dev-compose.sh down       # Stop; preserve local data and credentials.
scripts/dev-up.sh                 # Rebuild/restart; reuse the same data.
```

Use two browser profiles/private windows for a seller and buyer: register,
list/publish, offer/accept, then the buyer marks the trade as paid and both accounts
confirm the handover. The site also supports editing,
unpublish, withdraw/reject and cancellation. Public browse uses the existing
category/suburb/condition/price/status filters, sorting and pagination. Keyword,
full-text and geo search exist only in the local Search service; the live site
has no search route. Images are opaque references with no upload
or preview endpoint. Access/refresh tokens live in the browser's localStorage, shared by all tabs; the
access token (15 minutes) is refreshed silently and rotated once across tabs, and a rejected refresh ends the session.

Every mutation includes a UUID Idempotency-Key. Auth and listing PATCH still have
the unkeyed semantics documented in their contracts. On an uncertain keyed result,
retry the unchanged action in the same page: the client retains the original key.
There are no automatic mutation retries. Navigation and retries use live snapshots;
listing state may briefly lag Trade while MQ updates its projection. The system
never handles money: payment is settled between buyer and seller, and a cancelled
trade is not refunded by the site.

## End-to-end verification

```sh
scripts/e2e.sh                    # Default http://localhost:8088
scripts/e2e.sh https://market.mortyyjt.site
node --test scripts/tests/client.test.mjs     # Node check for the UI HTTP client
node scripts/tests/i18n-keys.mjs              # both string tables match; every key used exists
node scripts/tests/motion-css.mjs             # only transform/opacity animate, durations are motion tokens
node scripts/tests/photos.test.mjs            # photo compression limits, upload failures, photo list (no browser)
node scripts/tests/web-headers.mjs            # CSP and cache headers (needs the local stack)
# Browser smoke test (needs the local stack and a Chromium in the Playwright cache):
#   mkdir -p /tmp/pw && (cd /tmp/pw && npm i playwright-core) && PW_MODULE=/tmp/pw/node_modules/playwright-core node scripts/tests/browser-smoke.mjs
```

The curl + Python E2E creates unique seller/buyer accounts and two listings.
It completes register/login → create/publish → offer/accept → RESERVED → buyer marks
as paid → both handovers → SOLD, then cancels a paid trade and checks the
AVAILABLE projection. It polls only GETs, fails non-zero on
an unexpected response, and does not print credentials/tokens. At the end it
unpublishes AVAILABLE listings and archives its DRAFT/OFFLINE/SOLD listings,
preserving SOLD authority state and trade history. Cleanup also runs
on failure; RESERVED listings are left intact and reported. Accounts and transaction
history remain. The public URL command is an explicit write, not a read-only health check.

If Playwright and Chromium are already installed, the optional
`node scripts/tests/browser-smoke.mjs [base-url]` check exercises the visible UI
with separate seller/buyer sessions and desktop/mobile viewports. It creates test
records too. `PLAYWRIGHT_MODULE` and `PLAYWRIGHT_EXECUTABLE` can select existing
installations; there is no browser dependency for normal startup or the curl E2E.
Screenshots are written under ignored `scripts/target/screenshots/`.
