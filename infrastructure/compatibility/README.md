# M0-03 compatibility spike

Use JDK 21 and Docker with local Compose support. The spike adds no production code or runtime
infrastructure dependencies. `marketplace-compat` contains only tests. User/listing/gateway
Nacos dependencies, the load balancer, compat properties and the user endpoint are test-scoped.
The packaged server-lite JARs therefore keep their existing infrastructure-free behavior.

## Component integration tests

The default merge gate keeps PostgreSQL and Redis integration tests enabled, using random host
ports. It excludes `RocketMqCompatibilityIT` entirely, so it can run while dev core is UP or
alongside other worktree gates:

```sh
./mvnw -B verify
```

The messaging test is opt-in because remoting publishes the broker's fixed loopback ports
9876 and 10909–10912. Stop dev core and avoid other MQ-profile runs on this host first:

```sh
infrastructure/scripts/down.sh
./mvnw -B -Pcompat-mq verify
```

Testcontainers uses an isolated, random Compose project for just NameServer and broker,
reusing the real infrastructure configuration. It removes its own volumes afterward; the
fixed host ports still require the explicit profile despite isolated resource names.

All three integration classes use `@Testcontainers(disabledWithoutDocker = true)`. Skipping
when Docker is unavailable is the expected Testcontainers behavior; this spike did not simulate
a Docker-absent machine. `-DskipITs` is also available when intentionally running only the
existing unit/context tests; that is not a substitute for compatibility acceptance.

- Database: Boot autoconfigures the datasource and Flyway, applies a real PostgreSQL migration,
  then MyBatis-Plus inserts, selects, updates and deletes; migration history is checked.
- Redis: two independent Redisson clients contend for one lock; the loser cannot acquire until
  the owner releases it. The test uses an explicit lease, not the watchdog.
- Messaging: the Spring starter supplies `RocketMQTemplate`; a real push consumer receives
  an ordinary message and a timestamp timer message. The timer cannot arrive during the first
  two seconds of its five-second delay, and its delivery time is checked against timer granularity.
  Topic routes are awaited because broker registration is asynchronous. No gRPC proxy is needed.

## Real service discovery and gateway routing

Create a local `.env` from `.env.example` if needed. The script compiles/installs the reactor
with tests skipped, resolves test classpaths, then launches the actual user, listing and gateway
entry points with the **test-only** `compat` profile. It waits for healthy Nacos registrations
and requests the gateway route. Ports 19080–19082 must be free; Nacos defaults to localhost:8848
and can be changed through `NACOS_ADDR`. It always stops its three Java processes; their logs
remain in each module's ignored `target/compat-smoke.log`.

`discovery-smoke.py` runs `./mvnw -B -DskipTests install`, which writes this reactor's
SNAPSHOT artifacts into the local Maven repository (`~/.m2/repository`) before resolving the
test classpaths. It does not only compile into the worktree's `target/` directories.

```sh
infrastructure/scripts/up.sh core
infrastructure/scripts/wait-healthy.sh
python3 infrastructure/compatibility/discovery-smoke.py
infrastructure/scripts/down.sh
```

The gateway test profile routes `/api/v1/users/**` to `lb://marketplace-user`; the response
comes from the user application's test-only `/api/v1/users/compat` endpoint. Listing registration
is verified independently through the Nacos instance API. Nothing here adds a business endpoint
to the production JAR or enables discovery in server-lite.

## Server-lite regression

After `./mvnw -B verify` has packaged the JARs:

```sh
python3 infrastructure/compatibility/server-lite-smoke.py
```

This builds the current JARs using the unmodified deploy Dockerfile and Compose file in a temporary
staging directory. A unique project and edge network isolate it from actual deployments. The
health endpoint must report user, listing and trade UP without any infrastructure or active
Spring profile. The script checks that discovery libraries and the test endpoint are absent
from the JARs, then removes its containers/networks. Built image tags remain in the local cache.

Exact versions, results and decisions are recorded in `docs/adr/ADR-001-version-matrix.md`;
`evidence/` contains the successful run's output excerpts. Full Maven and process logs are
local build artifacts rather than committed machine-specific paths.
