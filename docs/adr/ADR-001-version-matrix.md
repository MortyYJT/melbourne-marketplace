# ADR-001 Version matrix

Status: accepted — M0-03 compatibility verified on 2026-12-01 (M4 client selections remain deferred)

## Candidate matrix
| Component | Candidate | Why |
|---|---|---|
| JDK | Temurin 21 LTS | PRD; virtual threads for T5 |
| Spring Boot | 3.5.x (latest patch) | Spring Cloud Alibaba support lags Boot 4; Boot 3.5 is the safe intersection |
| Spring Cloud | 2025.0.x | matches Boot 3.5 |
| Spring Cloud Alibaba | 2025.0.x (Nacos discovery/config, Sentinel) | matches Spring Cloud 2025.0 |
| MyBatis-Plus | 3.5.x `mybatis-plus-spring-boot3-starter` | PRD |
| PostgreSQL | 17 | stable, logical decoding for Debezium |
| Flyway | managed by Boot BOM (+ `flyway-database-postgresql`) | |
| Redis / Redisson | Redis 7.4 / Redisson 3.x | |
| RocketMQ | broker 5.3.x; client decided by spike (remoting `rocketmq-spring-boot-starter` vs gRPC `rocketmq-client-java`) | timer (delay) messages needed |
| Elasticsearch | 8.x with `elasticsearch-java` | decided at M4 |
| Debezium | 3.x | decided at M4 |
| Testcontainers | managed by Boot BOM | |

## Chosen versions (M0-01)

Selected from Maven Central metadata on 2026-11-30:

| Component | Pinned version |
|---|---|
| JDK | Temurin 21.0.13.1+2 (user-local; latest GA from Adoptium API) |
| Maven / Apache Maven Wrapper | 3.9.16 / 3.3.4 (only-script distribution) |
| Spring Boot | 3.5.16 |
| Spring Cloud | 2025.0.3 |
| Spring Cloud Alibaba | 2025.0.0.0 |
| MyBatis-Plus Boot 3 starter | 3.5.19 |
| Java UUID Generator | 5.2.0 |
| Redisson | 3.52.0 |
| Testcontainers | 1.21.4, inherited from the Boot BOM |

These are the latest released patches in the requested Boot 3.5, Cloud 2025.0,
Alibaba 2025.0, MyBatis-Plus 3.5, Maven 3.9 and Redisson 3.x lines at selection time.
UUID Generator uses its latest stable release. The Alibaba
[official version table](https://sca.aliyun.com/en/docs/2025.x/overview/version-explain/)
explicitly maps Alibaba 2025.0.x to Boot 3.5.x and Cloud 2025.0.x; its example row
uses 3.5.0 / 2025.0.0. No fallback to another release train was needed.

Evidence: Maven Central `maven-metadata.xml` for
[Boot](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/maven-metadata.xml),
[Cloud](https://repo.maven.apache.org/maven2/org/springframework/cloud/spring-cloud-dependencies/maven-metadata.xml),
[Alibaba](https://repo.maven.apache.org/maven2/com/alibaba/cloud/spring-cloud-alibaba-dependencies/maven-metadata.xml),
[MyBatis-Plus](https://repo.maven.apache.org/maven2/com/baomidou/mybatis-plus-spring-boot3-starter/maven-metadata.xml),
[UUID Generator](https://repo.maven.apache.org/maven2/com/fasterxml/uuid/java-uuid-generator/maven-metadata.xml),
[Redisson](https://repo.maven.apache.org/maven2/org/redisson/redisson/maven-metadata.xml) and
[Maven](https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/maven-metadata.xml).

The parent imports Boot before Cloud and Alibaba so Boot wins overlapping imported
versions (including the JUnit/Testcontainers families). Importing a BOM manages
versions; it adds no runtime libraries. MyBatis-Plus, UUID Generator and Redisson
are managed only, with no infrastructure starters added in M0-01.

Local M0-01 evidence: all five context tests first failed with
`Unable to find a @SpringBootConfiguration`; adding the application entry points
made `./mvnw -B verify` pass (5 tests, no failures/errors/skips). The build used
Temurin 21.0.13.1+2. A temporary Maven Central mirror setting was needed for this
machine's network; no mirror is configured in the repository.
Each packaged JAR was then launched with `java -jar`; gateway/user/listing/trade/search
returned `{"status":"UP"}` from `/actuator/health` on ports 8080/8081/8082/8083/8084.
All five processes were stopped after the checks.

The Adoptium binary API resolved to `OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.13.1_2.tar.gz`.
The official download was too slow locally, so the same archive was obtained from
[Tsinghua's Adoptium mirror](https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jdk/aarch64/mac/).
Its SHA-256 matched the checksum in the
[Adoptium assets API](https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=aarch64&image_type=jdk&os=mac&vendor=eclipse):
`48067f2b7c958ed104a9d8a5749be7d25220b0a356b4d2d1bcfaab3e16ad0b14`.

At M0-01 this selection was provisional pending the real-component checks below.
Redisson remains on the chosen 3.x line rather than adopting a new major release.

## Rejected for now
Boot 4.x (ecosystem lag), Kafka, Seata, Kubernetes, sharding (PRD §4.3).

## Accepted compatibility matrix (M0-03)

Verified locally on 2026-12-01 using Temurin 21.0.13.1+2, Maven 3.9.16 and Docker Desktop
29.6.1 on Apple Silicon. No previously pinned version needed changing.

| Component | Exact tested version | Evidence / role |
|---|---|---|
| Spring Boot | 3.5.16 | Entire reactor, real DB application context, service entry points |
| Spring Cloud BOM | 2025.0.3 | Gateway and load-balancer dependencies below |
| Spring Cloud Alibaba / discovery starter | 2025.0.0.0 | Real user and listing registrations |
| Nacos server / client | 2.5.1 / 3.0.3 | Both registrations healthy, gateway resolves user |
| Gateway WebFlux / LoadBalancer | 4.3.5 / 4.3.3 | `/api/v1/users/**` through `lb://marketplace-user` |
| MyBatis-Plus Boot 3 starter | 3.5.19 | Insert/select/update/delete on migrated table |
| Flyway core + PostgreSQL module | 11.7.2 | Boot migration at startup; successful history row |
| PostgreSQL server / JDBC driver | 17.12 (`postgres:17`) / 42.7.11 | Real Testcontainers PostgreSQL |
| Redis server / Redisson | 7.4.12 (`redis:7.4`) / 3.52.0 | Independent clients contend, then transfer lock |
| RocketMQ broker | 5.3.2 | Real isolated NameServer + broker Compose fixture |
| RocketMQ Spring starter | 2.3.6 | `RocketMQTemplate` normal and timestamp-timer sends |
| RocketMQ remoting client/common/ACL family | 5.3.1 | Resolved by Alibaba BOM; actual tested dependency tree |
| Testcontainers | 1.21.4 | Boot-managed JUnit/PostgreSQL/Redis/Compose fixtures |

The accepted scope is this engineering matrix and these integration paths. The Elasticsearch
Java client and Debezium selections were deferred by this spike. The M4
extension is [ADR-011](ADR-011-search-cdc.md): ES/client 8.17.4 and Debezium
3.2.4.Final, with standalone JDK21/PG17 PoC evidence, accepted in ADR-011 (2026-12-02).

### Messaging decision

Choose **remoting `rocketmq-spring-boot-starter:2.3.6`**. It worked with Boot 3.5.16 and broker
5.3.2 for both normal delivery and absolute timestamp timers through
`RocketMQTemplate.syncSendDeliverTimeMills`. The ordinary and delayed bodies were consumed by
an actual `DefaultMQPushConsumer`. The final timer was scheduled at `1796119001909` ms UTC and
received at `1796119002046` ms UTC: **137 ms after due time**. It did not arrive during the
first two seconds of its five-second delay. The assertion allows the broker's one-second timer
granularity; it does not claim hard real-time scheduling.

The starter's upstream parent selects client 5.3.2, but our existing Alibaba BOM resolves the
remoting family to **5.3.1**. The successful test used that actual resolution; it is recorded
explicitly rather than silently claiming the client matched the broker. No override or BOM
change was required. This proves the used APIs, not every possible mixed-patch feature.

The existing NameServer/broker topology serves remoting directly; no proxy is required.
`rocketmq-client-java` gRPC would require a proxy and a different topology. It was not selected
or claimed incompatible: the simpler existing transport passed the requested checks. See
[Apache's Spring integration](https://github.com/apache/rocketmq-spring) and
[delay-message behavior](https://rocketmq.apache.org/docs/featureBehavior/02delaymessage/).

The spike initially tried creating a topic through the default `TBW102` route, which was not
published during startup. It now explicitly provisions the topic with the bundled broker
admin tool and awaits its NameServer route. Broker readiness and topic-route publication are
different events; this was a fixture readiness issue, not evidence of a version incompatibility.

### Commands and real output

From the repository root, with JDK 21 selected:

```sh
infrastructure/scripts/down.sh
./mvnw -B -Pcompat-mq verify
infrastructure/scripts/up.sh core
infrastructure/scripts/wait-healthy.sh
python3 infrastructure/compatibility/discovery-smoke.py
infrastructure/scripts/down.sh
python3 infrastructure/compatibility/server-lite-smoke.py
```

The messaging evidence below is produced with the opt-in `compat-mq` profile. The default
`./mvnw -B verify` excludes the fixed-port RocketMQ IT and keeps the random-port PostgreSQL
and Redis ITs enabled, allowing the default gate to coexist with dev core and other worktrees.
The default gate was separately run with all five dev-core services UP: **43 tests, 0 failures,
0 errors, 0 skipped**, in **17.745 seconds**. Database and Redis ITs ran, the MQ IT was excluded,
and dev core was still healthy afterward. The original conflict was first reproduced with a
targeted MQ run against dev core: `Bind for 127.0.0.1:9876 failed: port is already allocated`.
The successful full opt-in build output was:

```text
COMPAT PASS: Flyway migration + MyBatis-Plus insert/select/update/delete on PostgreSQL 17
COMPAT PASS: Redisson lock excludes another client and transfers after release on Redis 7.4
COMPAT PASS: RocketMQ starter 2.3.6 / broker 5.3.2 normal + timer; due=1796119001909 received=1796119002046 lagMs=137
Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
Total time: 46.686 s
```

Aggregated Surefire/Failsafe XML reports: **44 tests, 0 failures, 0 errors, 0 skipped**.
The three new component integration tests all ran against Docker. They use
`@Testcontainers(disabledWithoutDocker = true)`, whose expected behavior is to skip those
integration tests if Docker is unavailable. No Docker-absent run was demonstrated here. The existing context tests
also passed with discovery disabled and no Nacos server running.

The discovery smoke launched the actual user, listing and gateway application entry points
with their test classpaths and `compat` profile. Nacos returned healthy user `127.0.0.1:19081`
and listing `127.0.0.1:19082` registrations. The actual gateway response was:

```text
COMPAT PASS: gateway /api/v1/users/compat -> lb://marketplace-user: {"probe": "nacos-lb", "service": "marketplace-user"}
COMPAT PASS: unchanged server-lite stack, no infra/profile, {"status": "UP", "services": {"user": {"status": "UP"}, "listing": {"status": "UP"}, "trade": {"status": "UP"}}}
```

The latter ran the current packaged JARs through the unmodified server-lite Dockerfile and
Compose file in a unique local project with no infrastructure. Its containers and networks
were removed. Dev core was also stopped; Testcontainers cleaned its generated projects and
volumes. There are no remaining spike service processes or containers.

Reproduction details: [compatibility README](../../infrastructure/compatibility/README.md).
Actual successful output excerpts and resolved dependency versions:
[opt-in build](../../infrastructure/compatibility/evidence/verify.txt),
[default build with core UP](../../infrastructure/compatibility/evidence/default-verify.txt),
[discovery](../../infrastructure/compatibility/evidence/discovery.txt),
[server-lite](../../infrastructure/compatibility/evidence/server-lite.txt),
[dependencies](../../infrastructure/compatibility/evidence/dependencies.txt).
The database test was first observed failing with `relation "compat_account" does not exist`;
adding the Flyway migration made that same test pass. The Redis exclusion test passed against
a real Redis instance, with two distinct clients rather than reentrant calls from one client.

### What M1-02 must know

- Spike dependencies and fixtures are **test-scoped**. Production user/listing/gateway JARs
  have not acquired infrastructure dependencies. M1 must deliberately add its runtime DB
  starter, driver and both Flyway modules, and configure the datasource in an opt-in profile
  while server-lite still needs to start without a database. Do not copy the spike table into
  business migrations: it is a disposable compatibility fixture.
- Keep MyBatis-Plus at 3.5.19 and let Boot manage Flyway 11.7.2 and JDBC 42.7.11. The separate
  `flyway-database-postgresql` module is required in addition to core. Use each service's own
  database role and preserve the existing common web/error/internal-token behavior.
- Discovery needs both Nacos HTTP 8848 and client gRPC 9848. The tested Nacos client is 3.0.3
  against server 2.5.1. The test profile advertises loopback for host Java processes; container
  deployment must advertise an address reachable by its gateway.
- Load-balanced gateway routes require the LoadBalancer starter and the current
  `spring.cloud.gateway.server.webflux.routes` configuration prefix. Keep server-lite's static
  health URLs and no-infrastructure defaults intact.
- Timer delivery is not an expiry correctness mechanism by itself. M3 still needs its database
  state checks/fallback and idempotent consumption. This spike tests a fixed Redisson lease;
  it does not validate watchdog renewal or business lock policy.
