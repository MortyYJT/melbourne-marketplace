# ADR-007 Primary keys: UUIDv7

Status: accepted (2026-11-30)

UUIDv7 generated in Java (`com.fasterxml.uuid:java-uuid-generator`). Time-ordered so B-tree
inserts stay append-mostly; globally unique so outbox events, idempotent commands and
cross-service references need no coordination. Cost: 16 bytes vs 8 for bigint. Stored as
PostgreSQL `uuid`.
