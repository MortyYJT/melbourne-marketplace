# ADR-001 Version matrix

Status: proposed — finalised by task M0-03 with recorded evidence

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

This selection does not finalise the ADR: M0-03 must still prove Nacos, database,
Redis and messaging compatibility with real components. Redisson remains on the
candidate 3.x line rather than adopting a new major release in the skeleton.

## Rejected for now
Boot 4.x (ecosystem lag), Kafka, Seata, Kubernetes, sharding (PRD §4.3).

## Verification (M0-03)
Minimal integration tests proving: Boot app starts with Nacos discovery; gateway routes to a
registered service; MyBatis-Plus + Flyway against PostgreSQL (Testcontainers); RocketMQ
send/consume incl. a delayed message; Redisson lock. Record exact versions + test output here.
