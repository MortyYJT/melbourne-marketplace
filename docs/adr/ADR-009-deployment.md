# ADR-009 Public deployment on the shared small server

Status: accepted (2026-11-30)

## Context
Owner needs the project reachable online from 2026-12-01 (resume work). The only server is a
2 vCPU / 3.6 GiB VM (~2 GiB free) that already runs another production app and a personal
site behind one Caddy instance. The full stack (Nacos, RocketMQ, Elasticsearch, five JVMs)
needs > 4 GiB and would put the other production app at risk of OOM.

## Decision
- Two deployment profiles:
  - `full` (local / experiments): everything in PRD, used for all benchmarks and fault tests.
  - `server-lite` (public demo): PostgreSQL, Redis, gateway, user, listing, trade, static web.
    No Nacos (Spring Cloud simple discovery with static URLs), no Elasticsearch/search service.
    RocketMQ joins only if a measured memory budget allows (namesrv+broker with small heaps);
    otherwise trade→listing projection events stay in the trade outbox until MQ is available
    and the public demo says so. Every JVM: `-Xmx160m -XX:+UseSerialGC`, container mem limit.
  - Hard budget for the whole project on that server: 1.2 GiB container memory limits total.
- Ingress: a new site block in the existing Caddy for `market.mortyyjt.site` reverse-proxying to
  our gateway on the shared Docker network. Requires a DNS A record (owner, DNSPod).
  Caddy change: back up Caddyfile, `caddy validate`, then `caddy reload` (graceful); rollback =
  restore backup + reload.
- Our containers use their own compose project `marketplace`, own volumes, no published ports.
- Performance numbers are never measured on this server (shared, noisy); README states the demo
  is single-node and not high-availability (PRD D10).

## Risks
- Memory pressure on the other app: mitigated by hard container limits and checking
  `free -h`/`docker stats` before and after each deploy.
