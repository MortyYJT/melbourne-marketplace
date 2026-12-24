# Melbourne Marketplace

[![CI](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml)

Melbourne Marketplace helps people in Melbourne arrange local second-hand sales
and free pickups. The [v1.0 requirements](docs/PRD.md) and [roadmap](docs/ROADMAP.md)
describe the rebuild. Follow the [architecture](docs/ARCHITECTURE.md) and
[API contracts](docs/contracts/README.md) for new work.

## Build and test

Use JDK 21, Docker and the Maven wrapper. The integration tests start disposable
PostgreSQL 17 and Redis 7.4 containers and generate their own test keys. Run
from the repository root.

```sh
java -version
./mvnw -B verify
```

The root reactor builds seven modules. Only `marketplace-app` produces a Spring
Boot executable. The first migration creates the suburb and account tables.
The application tests check the shared authentication context, successful
writes across both modules and rollback on failure. The remaining schema and
browser journeys have separate [acceptance gates](docs/ROADMAP.md).

For a standalone process, provide a private, isolated PostgreSQL database through
`spring.datasource.url`, `spring.datasource.username` and
`spring.datasource.password`. Configure `marketplace.auth.public-key` with the
public key resource and `marketplace.auth.redis-address` with the authentication
Redis URI. Use `marketplace.auth.redis-password` if required. Keep credentials
outside the repository. Flyway runs on startup. Do not point this build at an
existing installation.

## Reproducing the earlier implementation

The earlier services live under `marketplace-legacy` while their regression
coverage moves into the new modules. They have a separate reactor. CI still
runs their checks, including the broker restart and search fixtures.

```sh
(umask 022 && ./mvnw -B -f marketplace-legacy/pom.xml verify)
```

Run one copy of that suite at a time. The broker test needs ports 19876, 11909
and 11911. Use an isolated Docker host. See the [baseline evidence](docs/testing/v1-baseline.md)
for the file mode dependency and the [contract checks](docs/contracts/README.md)
for the HTTP and event examples.

The former web client, deployment scripts and [performance report](docs/REPORT.md)
refer to the historical services. Reproduce the original layout from Git commit
`9993a57`. Keep those environments and credentials separate from v1.0.
