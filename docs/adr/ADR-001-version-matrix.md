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

## Rejected for now
Boot 4.x (ecosystem lag), Kafka, Seata, Kubernetes, sharding (PRD §4.3).

## Verification (M0-03)
Minimal integration tests proving: Boot app starts with Nacos discovery; gateway routes to a
registered service; MyBatis-Plus + Flyway against PostgreSQL (Testcontainers); RocketMQ
send/consume incl. a delayed message; Redisson lock. Record exact versions + test output here.
