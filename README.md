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
Boot executable. Flyway migrations create 26 tables on a fresh database.
The tests cover concurrent startup, cross-module rollback, account sessions
and changes to contact channels. See the [roadmap](docs/ROADMAP.md) for the
remaining browser and release checks.

## Run the application locally

Use an isolated PostgreSQL 17 database and a dedicated Redis 7.4 instance for
authentication. Flyway runs at startup. Keep test credentials and key files
outside the checkout. Do not connect to an existing installation.

| Environment variable | Value |
| --- | --- |
| `SPRING_DATASOURCE_URL` | PostgreSQL JDBC URL for the disposable database |
| `SPRING_DATASOURCE_USERNAME` | Database role with permission to apply migrations |
| `SPRING_DATASOURCE_PASSWORD` | Password for that role |
| `MARKETPLACE_AUTH_PUBLIC_KEY` | File URI for the RSA public key in X.509 PEM format |
| `MARKETPLACE_AUTH_PRIVATE_KEY` | File URI for the matching PKCS#8 PEM private key |
| `MARKETPLACE_AUTH_ORIGIN` | Exact trusted HTTPS origin, including any non-default port, with no path or trailing slash |
| `MARKETPLACE_AUTH_REDIS_ADDRESS` | URI of the authentication Redis instance |
| `MARKETPLACE_AUTH_REDIS_PASSWORD` | Redis password if the instance requires one |

Use a key pair of at least 2048 bits. Replicas must share the same key pair,
trusted origin, database and authentication Redis. After the build, supply
the settings above and start the packaged application on loopback.

```sh
java -jar marketplace-app/target/marketplace-app-*.jar --server.address=127.0.0.1
```

A direct HTTP smoke test can verify that an anonymous request to
`GET /api/v1/users/me` returns 401 without a session cookie. Browser testing
of secure refresh cookies requires HTTPS at the configured origin.

### Existing contact rows

Migration V5 adds `contact_value_not_blank` with `NOT VALID`. PostgreSQL
checks new and updated values immediately. Earlier rows are left intact.
An existing blank value does not count toward a trade's contact coverage.
The owner can replace or remove it without changing the original grant.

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
