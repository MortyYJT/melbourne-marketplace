# Melbourne Marketplace

[![CI](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/MortyYJT/melbourne-marketplace/actions/workflows/ci.yml)

Melbourne Marketplace is a learning-oriented Java backend for a local C2C second-hand marketplace serving Melbourne residents and students. Five services separate gateway routing, users, listings, trades and search; the engineering roadmap focuses on explainable concurrency, reliable events, caching, search and service governance. This skeleton provides independent application startup and health checks; business features follow the [roadmap](docs/ROADMAP.md).

## Prerequisites

- JDK 21 (Eclipse Temurin recommended).
- A POSIX shell with `curl` or `wget` and `unzip` on macOS/Linux; PowerShell on Windows.
- Internet access for the first Maven Wrapper build. Global Maven is not required.
- No database, Redis, Nacos or other infrastructure is required for the skeleton.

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
java -jar marketplace-user/target/marketplace-user-0.1.0-SNAPSHOT.jar
```

In another terminal:

```sh
curl --fail http://localhost:8081/actuator/health
# {"status":"UP"}
```

Use `./mvnw -pl marketplace-user -am verify` to build one service and its reactor dependencies. Stop a running service with Ctrl+C. On Windows use `mvnw.cmd -B verify`.

## Modules

| Module | Role | HTTP port / stack |
|---|---|---|
| `marketplace-common` | Shared technical library (plain JAR, no domain types) | — |
| `marketplace-gateway` | Gateway | 8080 / WebFlux (Netty) |
| `marketplace-user` | Accounts and identity | 8081 / MVC (Tomcat) |
| `marketplace-listing` | Listing metadata and public projections | 8082 / MVC (Tomcat) |
| `marketplace-trade` | Authoritative tradability and trades | 8083 / MVC (Tomcat) |
| `marketplace-search` | Derived search index | 8084 / MVC (Tomcat) |

Each application exposes `/actuator/health`. Context-load tests run without external infrastructure. The parent POM manages versions, while each module declares the libraries it actually uses; see [ADR-001](docs/adr/ADR-001-version-matrix.md) for the selected versions and remaining compatibility work.

## Public demo deployment

The [server-lite deployment guide](deploy/README.md) describes the static landing page, nginx ingress through the existing Caddy network, four bounded-memory JVM containers, health verification and rollback. It is a single-node demonstration with simulated payments; marketplace features remain planned. Build images on the target server using `deploy/deploy.sh`; no database or messaging infrastructure is required for the current skeleton.
